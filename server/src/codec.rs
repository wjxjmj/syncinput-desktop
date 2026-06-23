use axum::extract::ws::Message;
use bytes::Bytes;
use serde_json::Value;

const MAGIC: &[u8; 4] = b"SI1\0";
const ALG_ZSTD: u8 = 1;

pub fn decode_message(message: Message, max_bytes: usize) -> Result<String, String> {
    match message {
        Message::Text(text) => {
            if text.len() > max_bytes {
                return Err("message too large".into());
            }
            Ok(text.to_string())
        }
        Message::Binary(bytes) => decode_binary(&bytes, max_bytes),
        Message::Ping(_) | Message::Pong(_) => {
            Err("control frame is not a protocol message".into())
        }
        Message::Close(_) => Err("connection closed".into()),
    }
}

pub fn encode_value(
    value: &Value,
    supports_zstd: bool,
    compressible: bool,
    compression_min_bytes: usize,
    zstd_level: i32,
) -> Result<Message, String> {
    let data = serde_json::to_vec(value).map_err(|err| err.to_string())?;
    if supports_zstd && compressible && data.len() >= compression_min_bytes {
        let compressed = zstd::bulk::compress(&data, zstd_level).map_err(|err| err.to_string())?;
        let mut frame = Vec::with_capacity(MAGIC.len() + 1 + compressed.len());
        frame.extend_from_slice(MAGIC);
        frame.push(ALG_ZSTD);
        frame.extend_from_slice(&compressed);
        return Ok(Message::Binary(Bytes::from(frame)));
    }

    let text = String::from_utf8(data).map_err(|err| err.to_string())?;
    Ok(Message::Text(text.into()))
}

fn decode_binary(bytes: &Bytes, max_bytes: usize) -> Result<String, String> {
    if bytes.len() < MAGIC.len() + 1 || &bytes[..MAGIC.len()] != MAGIC {
        return Err("unknown binary frame format".into());
    }

    match bytes[MAGIC.len()] {
        ALG_ZSTD => {
            let decoded = zstd::bulk::decompress(&bytes[MAGIC.len() + 1..], max_bytes)
                .map_err(|err| err.to_string())?;
            String::from_utf8(decoded).map_err(|err| err.to_string())
        }
        _ => Err("unknown compression algorithm".into()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn zstd_binary_roundtrip() {
        let value = json!({
            "type": "state",
            "payload": {
                "kind": "text",
                "text": "hello ".repeat(1000)
            }
        });
        let frame = encode_value(&value, true, true, 128, 3).unwrap();
        let decoded = decode_message(frame, 1024 * 1024).unwrap();
        let decoded_value: Value = serde_json::from_str(&decoded).unwrap();
        assert_eq!(decoded_value, value);
    }
}
