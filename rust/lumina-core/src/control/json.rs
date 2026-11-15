//! Bounded JSON payload parsing: a shape pre-pass that caps depth, size and
//! element counts before any typed deserialization.

use super::*;

pub(super) struct JsonBudget {
    pub(super) depth: usize,
    pub(super) nodes: usize,
    sequence_limit: usize,
}

impl JsonBudget {
    pub(super) fn visit<E: DeError>(&mut self) -> std::result::Result<(), E> {
        self.nodes = self
            .nodes
            .checked_add(1)
            .ok_or_else(|| E::custom("JSON node budget overflow"))?;
        if self.nodes > MAX_JSON_NODES {
            return Err(E::custom("JSON node budget exceeded"));
        }
        Ok(())
    }

    pub(super) fn enter<E: DeError>(&mut self) -> std::result::Result<(), E> {
        self.depth = self
            .depth
            .checked_add(1)
            .ok_or_else(|| E::custom("JSON nesting depth overflow"))?;
        if self.depth > MAX_JSON_DEPTH {
            return Err(E::custom("JSON nesting depth exceeded"));
        }
        Ok(())
    }

    pub(super) fn leave(&mut self) {
        self.depth = self.depth.saturating_sub(1);
    }
}

pub(super) struct JsonShapeSeed<'a> {
    pub(super) budget: &'a mut JsonBudget,
}

impl<'de> serde::de::DeserializeSeed<'de> for JsonShapeSeed<'_> {
    type Value = ();

    fn deserialize<D>(self, deserializer: D) -> std::result::Result<Self::Value, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        deserializer.deserialize_any(JsonShapeVisitor {
            budget: self.budget,
        })
    }
}

pub(super) struct JsonShapeVisitor<'a> {
    pub(super) budget: &'a mut JsonBudget,
}

impl<'de> Visitor<'de> for JsonShapeVisitor<'_> {
    type Value = ();

    fn expecting(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("a bounded JSON value")
    }

    fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_i64<E>(self, _: i64) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_u64<E>(self, _: u64) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_f64<E>(self, _: f64) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_str<E>(self, value: &str) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()?;
        if value.len() > MAX_CONTROL_PAYLOAD_BYTES {
            return Err(E::custom("JSON string exceeds control payload limit"));
        }
        Ok(())
    }

    fn visit_borrowed_str<E>(self, value: &'de str) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.visit_str(value)
    }

    fn visit_string<E>(self, value: String) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.visit_str(&value)
    }

    fn visit_none<E>(self) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_unit<E>(self) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_some<D>(self, deserializer: D) -> std::result::Result<Self::Value, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        deserializer.deserialize_any(self)
    }

    fn visit_newtype_struct<D>(self, deserializer: D) -> std::result::Result<Self::Value, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        deserializer.deserialize_any(self)
    }

    fn visit_seq<A>(self, mut sequence: A) -> std::result::Result<Self::Value, A::Error>
    where
        A: SeqAccess<'de>,
    {
        self.budget.visit()?;
        self.budget.enter()?;
        let mut items = 0usize;
        while sequence
            .next_element_seed(JsonShapeSeed {
                budget: self.budget,
            })?
            .is_some()
        {
            items = items
                .checked_add(1)
                .ok_or_else(|| A::Error::custom("JSON collection item budget overflow"))?;
            if items > self.budget.sequence_limit {
                return Err(A::Error::custom("JSON collection item budget exceeded"));
            }
        }
        self.budget.leave();
        Ok(())
    }

    fn visit_map<A>(self, mut map: A) -> std::result::Result<Self::Value, A::Error>
    where
        A: MapAccess<'de>,
    {
        self.budget.visit()?;
        self.budget.enter()?;
        let mut entries = 0usize;
        while map.next_key::<IgnoredAny>()?.is_some() {
            entries = entries
                .checked_add(1)
                .ok_or_else(|| A::Error::custom("JSON object item budget overflow"))?;
            if entries > MAX_JSON_COLLECTION_ITEMS {
                return Err(A::Error::custom("JSON object item budget exceeded"));
            }
            map.next_value_seed(JsonShapeSeed {
                budget: self.budget,
            })?;
        }
        self.budget.leave();
        Ok(())
    }
}

pub(super) fn validate_json_shape(payload: &[u8]) -> Result<()> {
    validate_json_sequences(payload, MAX_JSON_COLLECTION_ITEMS)
}

pub(super) fn validate_json_sequences(payload: &[u8], sequence_limit: usize) -> Result<()> {
    if payload.len() > MAX_CONTROL_PAYLOAD_BYTES {
        return Err(LuminaError::Transport(
            "JSON payload exceeds configured limit".into(),
        ));
    }
    let mut budget = JsonBudget {
        depth: 0,
        nodes: 0,
        sequence_limit,
    };
    let mut deserializer = serde_json::Deserializer::from_slice(payload);
    deserializer
        .deserialize_any(JsonShapeVisitor {
            budget: &mut budget,
        })
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    deserializer
        .end()
        .map_err(|error| LuminaError::Transport(error.to_string()))
}

/// Parse a wire payload under the shared JSON depth, node and collection budget.
pub fn parse_json<T: DeserializeOwned>(payload: &[u8]) -> Result<T> {
    validate_json_shape(payload)?;
    serde_json::from_slice(payload).map_err(|error| LuminaError::Transport(error.to_string()))
}
