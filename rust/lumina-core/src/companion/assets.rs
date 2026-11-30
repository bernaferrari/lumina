//! Content-addressed icon delivery. References carry no paths or commands;
//! bounded batches keep decorative assets separate from desktop state.
use super::{CompanionAsset, CompanionResponse};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

pub const MAX_ASSET_HASHES: usize = 8;
pub const MAX_ASSET_BATCH_BASE64_BYTES: usize = 64 * 1024;

pub fn validate_hash(hash: &str) -> Result<(), String> {
    if hash.len() != 40
        || !hash
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
    {
        return Err("icon content address is malformed".into());
    }
    Ok(())
}

pub fn parse_hashes(target: Option<&str>) -> Result<Vec<String>, String> {
    let target = target.ok_or("icon content addresses are required")?;
    if target.len() > 512 {
        return Err("too many icon content addresses".into());
    }
    let hashes: Vec<String> = serde_json::from_str(target)
        .map_err(|_| "icon content addresses must be an array".to_owned())?;
    validate_hashes(&hashes)?;
    Ok(hashes)
}

fn validate_hashes(hashes: &[String]) -> Result<(), String> {
    if hashes.is_empty() || hashes.len() > MAX_ASSET_HASHES {
        return Err("icon request exceeds its batch limit".into());
    }
    let mut seen = HashSet::new();
    for hash in hashes {
        validate_hash(hash)?;
        if !seen.insert(hash) {
            return Err("icon request repeats a content address".into());
        }
    }
    Ok(())
}

pub(super) fn validate_reference(asset: &CompanionAsset) -> Result<(), String> {
    validate_hash(
        asset
            .hash
            .as_deref()
            .ok_or("icon reference has no content address")?,
    )?;
    if !matches!(asset.kind.as_str(), "app_icon" | "menu_glyph")
        || asset.mime_type != "image/png"
        || !(1..=64).contains(&asset.width)
        || !(1..=64).contains(&asset.height)
    {
        return Err("icon reference exceeds its bounded format".into());
    }
    Ok(())
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionAssetBatch {
    pub assets: Vec<CompanionAsset>,
    /// Known assets that did not fit this record. Missing hashes are unavailable.
    pub deferred: Vec<String>,
}

impl CompanionAssetBatch {
    pub fn select<'a>(
        hashes: &[String],
        mut lookup: impl FnMut(&str) -> Option<&'a CompanionAsset>,
    ) -> Result<Self, String> {
        validate_hashes(hashes)?;
        let mut batch = Self {
            assets: Vec::new(),
            deferred: Vec::new(),
        };
        let mut bytes = 0usize;
        for hash in hashes {
            let Some(asset) = lookup(hash) else { continue };
            if asset.data_base64.len() > MAX_ASSET_BATCH_BASE64_BYTES {
                continue;
            }
            if bytes + asset.data_base64.len() > MAX_ASSET_BATCH_BASE64_BYTES {
                batch.deferred.push(hash.clone());
            } else {
                bytes += asset.data_base64.len();
                batch.assets.push(asset.clone());
            }
        }
        batch.validate()?;
        Ok(batch)
    }

    pub fn validate(&self) -> Result<(), String> {
        if self.assets.len() + self.deferred.len() > MAX_ASSET_HASHES {
            return Err("icon reply exceeds its batch limit".into());
        }
        let mut seen = HashSet::new();
        let mut bytes = 0usize;
        for asset in &self.assets {
            super::validate_optional_asset(Some(asset))?;
            validate_reference(asset)?;
            let Some(hash) = asset.hash.as_deref() else {
                return Err("icon reply contains an empty or repeated asset".into());
            };
            if asset.data_base64.is_empty() || !seen.insert(hash) {
                return Err("icon reply contains an empty or repeated asset".into());
            }
            bytes += asset.data_base64.len();
        }
        if bytes > MAX_ASSET_BATCH_BASE64_BYTES {
            return Err("icon reply exceeds its byte limit".into());
        }
        for hash in &self.deferred {
            validate_hash(hash)?;
            if !seen.insert(hash) {
                return Err("icon reply repeats a content address".into());
            }
        }
        Ok(())
    }
}

impl CompanionResponse {
    pub fn with_assets(request_id: impl Into<String>, batch: CompanionAssetBatch) -> Self {
        let mut response = Self::applied(request_id);
        response.outcome = None;
        response.asset_batch = Some(batch);
        response
    }

    /// Apply only to the transmitted copy: cached canonical mutations retain
    /// their complete assets and replay identity.
    pub fn project_menu_asset_references(&mut self) {
        if let Some(snapshot) = self.snapshot.as_mut() {
            for item in &mut snapshot.menu {
                if let Some(asset) = item.icon.as_mut()
                    && validate_reference(asset).is_ok()
                {
                    asset.data_base64.clear();
                }
            }
        }
    }
}
