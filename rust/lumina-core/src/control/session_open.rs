//! Session-open intent and acknowledgement payloads negotiated before media starts.

use serde::{Deserialize, Serialize};

use crate::capabilities::VideoCodec;

use super::constants::{
    SESSION_FEATURE_CONTROL_ONLY, SESSION_FEATURE_VIDEO, SESSION_PROTOCOL_VERSION,
    SESSION_UNSUPPORTED_VERSION_CODE, SESSION_UNSUPPORTED_VERSION_MESSAGE,
};
use super::payloads::StreamConfigPayload;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SessionOpenPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub protocol_version: Option<i32>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub features: Vec<String>,
    /// Version-1 compatibility field used by old viewers and hosts.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video_profile: Option<StreamConfigPayload>,
}

impl SessionOpenPayload {
    /// Preserve the original compact wire shape for existing peers.
    pub fn legacy(video: bool) -> Self {
        Self {
            protocol_version: None,
            features: Vec::new(),
            video: Some(video),
            video_profile: None,
        }
    }

    /// Build the versioned shape used by the shared engine contract.
    pub fn versioned(video: bool) -> Self {
        Self {
            protocol_version: Some(SESSION_PROTOCOL_VERSION),
            features: vec![if video {
                SESSION_FEATURE_VIDEO.to_owned()
            } else {
                SESSION_FEATURE_CONTROL_ONLY.to_owned()
            }],
            video: Some(video),
            video_profile: None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SessionOpenErrorPayload {
    pub code: String,
    pub message: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub supported_versions: Vec<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub received_version: Option<i32>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SessionOpenAckPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub protocol_version: Option<i32>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub features: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video: Option<bool>,
    /// Only sent when the viewer requested codec_report. Legacy ACKs stay byte-compatible.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video_codec: Option<VideoCodec>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video_profile: Option<StreamConfigPayload>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<SessionOpenErrorPayload>,
}

impl SessionOpenAckPayload {
    /// Return a legacy-shaped acknowledgement when the request was legacy;
    /// versioned peers receive the normalized version-1 response envelope.
    pub fn accepted_for(request: &SessionOpenPayload, video: bool) -> Self {
        let legacy = request.protocol_version.is_none()
            && request.features.is_empty()
            && request.video.is_some();
        if legacy {
            return Self {
                protocol_version: None,
                features: Vec::new(),
                video: Some(video),
                video_codec: None,
                video_profile: None,
                error: None,
            };
        }
        Self {
            protocol_version: Some(SESSION_PROTOCOL_VERSION),
            features: vec![if video {
                SESSION_FEATURE_VIDEO.to_owned()
            } else {
                SESSION_FEATURE_CONTROL_ONLY.to_owned()
            }],
            video: Some(video),
            video_codec: None,
            video_profile: None,
            error: None,
        }
    }

    /// Build the stable, bounded rejection envelope for an unsupported version.
    pub fn unsupported_version(received_version: i32) -> Self {
        Self {
            protocol_version: None,
            features: Vec::new(),
            video: None,
            video_codec: None,
            video_profile: None,
            error: Some(SessionOpenErrorPayload {
                code: SESSION_UNSUPPORTED_VERSION_CODE.to_owned(),
                message: SESSION_UNSUPPORTED_VERSION_MESSAGE.to_owned(),
                supported_versions: vec![SESSION_PROTOCOL_VERSION],
                received_version: Some(received_version),
            }),
        }
    }

    pub fn as_intent(&self) -> SessionOpenPayload {
        SessionOpenPayload {
            protocol_version: self.protocol_version,
            features: self.features.clone(),
            video: self.video,
            video_profile: self.video_profile.clone(),
        }
    }
}
