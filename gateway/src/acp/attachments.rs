use super::*;
use crate::{files, mock::Prompt};
use base64::{Engine, engine::general_purpose::STANDARD};
use std::{io::Read, path::Path};

const CODEX_IMAGE_MARKER: &str = "[@image](data:image/";

/// Codex replays inline prompt images as text markers appended to the prompt.
/// Recover them as media before matching the replay to the admitted message.
pub(super) fn restore_codex_replay_images(
    tx: &rusqlite::Transaction,
    body: &mut Value,
) -> Api<bool> {
    let Some(mut text) = body["text"].as_str().filter(|_| body["type"] == "user") else {
        return Ok(false);
    };
    let mut images = Vec::new();
    while let Some((prefix, marker)) = text
        .trim_end()
        .strip_suffix(')')
        .and_then(|tail| tail.rsplit_once(CODEX_IMAGE_MARKER))
    {
        let Some((subtype, data)) = marker.split_once(";base64,") else {
            break;
        };
        let mime = format!("image/{subtype}");
        if subtype.is_empty() || mime.parse::<mime_guess::Mime>().is_err() {
            break;
        }
        let Ok(bytes) = STANDARD.decode(data) else {
            break;
        };
        if bytes.is_empty() {
            break;
        }
        images.push((mime, bytes));
        text = prefix;
    }
    if images.is_empty() {
        return Ok(false);
    }

    body["text"] = json!(text);
    let mut attachments = match body["files"].take() {
        Value::Array(files) => files,
        _ => vec![],
    };
    let structured = attachments.len();
    for (mime, bytes) in images.into_iter().rev() {
        let hash = files::media_hash(&bytes);
        let uri = format!("media:{hash}");
        files::store_media(tx, "codex", &hash, &mime, &bytes)?;
        if !attachments[..structured]
            .iter()
            .any(|file| file["uri"] == uri)
        {
            attachments.push(json!({"uri":uri,"mime":mime,"bytes":bytes.len()}));
        }
    }
    body["files"] = json!(attachments);
    Ok(true)
}

struct Blob {
    hash: String,
    mime: String,
    bytes: Vec<u8>,
}
pub(super) struct Prepared {
    pub blocks: Vec<Value>,
    pub user: Value,
    blobs: Vec<Blob>,
}
impl Prepared {
    pub fn persist(&self, tx: &rusqlite::Transaction, harness: &str) -> Api<()> {
        for blob in &self.blobs {
            files::store_media(tx, harness, &blob.hash, &blob.mime, &blob.bytes)?;
        }
        Ok(())
    }
}

pub(super) fn prepare(c: &Core, e: &Entry, caps: &Value, p: &Prompt) -> Api<Prepared> {
    let mut result = Prepared {
        blocks: Vec::new(),
        user: p.user_message(),
        blobs: Vec::new(),
    };
    if !p.text.trim().is_empty() || p.agents.is_some() || p.skills.is_some() {
        let mut text = json!({"type":"text","text":p.text});
        for (field, mentions) in [("agents", &p.agents), ("skills", &p.skills)] {
            if let Some(items) = mentions {
                text["_meta"]["cc.linebreak/mentions"][field] = json!(items);
            }
        }
        result.blocks.push(text);
    }
    let mut attachments = Vec::new();
    for file in p.files.iter().flatten() {
        let uri = file["uri"].as_str().ok_or(BAD)?;
        let (block, entry) = attachment(c, e, caps, file, uri, &mut result.blobs)?;
        result.blocks.push(block);
        attachments.push(entry);
    }
    if let Some(paths) = result.user["metadata"]["attachments"].as_array() {
        for file in paths {
            let path = Path::new(file["path"].as_str().ok_or(BAD)?);
            let uri = url::Url::from_file_path(path).map_err(|_| BAD)?;
            if p.files.iter().flatten().any(|f| f["uri"] == uri.as_str()) {
                continue;
            }
            let (block, entry) = attachment(c, e, caps, file, uri.as_str(), &mut result.blobs)?;
            result.blocks.push(block);
            // Android already renders ordinary PathAttachments via metadata.
            if entry["uri"]
                .as_str()
                .is_some_and(|s| s.starts_with("media:"))
                || entry.get("data").is_some()
            {
                attachments.push(entry);
            }
        }
    }
    if result.blocks.is_empty() {
        return Err(BAD);
    }
    if !attachments.is_empty() {
        result.user["files"] = json!(attachments);
    }
    Ok(result)
}

fn attachment(
    c: &Core,
    e: &Entry,
    caps: &Value,
    input: &Value,
    uri: &str,
    blobs: &mut Vec<Blob>,
) -> Api<(Value, Value)> {
    let mut entry = input.clone();
    entry.as_object_mut().ok_or(BAD)?.remove("path");
    let (mime, name, bytes) = if let Some(data) = uri.strip_prefix("data:") {
        let (mime, data) = data.split_once(";base64,").ok_or(BAD)?;
        (
            mime.to_owned(),
            input["name"].as_str().unwrap_or("Attachment").to_owned(),
            STANDARD.decode(data).map_err(|_| BAD)?,
        )
    } else {
        let logical = url::Url::parse(uri)
            .ok()
            .and_then(|u| u.to_file_path().ok())
            .ok_or(UNSUPPORTED)?;
        let path = files::attachment_path(&c.db, e, files::upload_root(c), &logical)?;
        let name = input["name"]
            .as_str()
            .or(logical.file_name().and_then(|n| n.to_str()))
            .unwrap_or("File")
            .to_owned();
        let mime = input["mime"]
            .as_str()
            .map(str::to_owned)
            .unwrap_or_else(|| {
                mime_guess::from_path(&logical)
                    .first_or_octet_stream()
                    .to_string()
            });
        let mut file = files::pinned(&path, rustix::fs::OFlags::RDONLY)?;
        let meta = file.metadata().map_err(files::fs_error)?;
        if !meta.is_file() {
            return Err(LOCATION);
        }
        entry["uri"] = json!(uri);
        entry["mime"] = json!(mime);
        entry["name"] = json!(name);
        entry["bytes"] = json!(meta.len());
        // Ordinary workspace mentions already have an address the harness can read.
        if !(mime.starts_with("image/") && input["mention"].is_null()
            || mime.starts_with("text/") && files::is_upload(&logical))
        {
            let resource = url::Url::from_file_path(path).map_err(|_| BAD)?;
            return Ok((
                json!({"type":"resource_link","uri":resource.as_str(),"name":name,"mimeType":mime}),
                entry,
            ));
        }
        let mut bytes = Vec::new();
        file.read_to_end(&mut bytes).map_err(files::fs_error)?;
        (mime, name, bytes)
    };
    entry["mime"] = json!(mime);
    entry["name"] = json!(name);
    entry["bytes"] = json!(bytes.len());
    if mime.starts_with("text/") {
        let text = std::str::from_utf8(&bytes).map_err(|_| BAD)?;
        entry["data"] = json!(STANDARD.encode(&bytes));
        entry["source"] = json!({"type":"inline"});
        entry.as_object_mut().unwrap().remove("uri");
        return Ok((json!({"type":"text","text":text}), entry));
    }
    if !mime.starts_with("image/") || caps["promptCapabilities"]["image"] != true {
        return Err(UNSUPPORTED);
    }
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n")
        && bytes.get(12..16) == Some(b"IHDR")
        && bytes.len() >= 24
    {
        for (field, start) in [("width", 16), ("height", 20)] {
            let size = u32::from_be_bytes(bytes[start..start + 4].try_into().unwrap());
            if size > 0 {
                entry[field] = json!(size);
            }
        }
    }
    axum::http::HeaderValue::from_str(&mime).map_err(|_| BAD)?;
    let hash = files::media_hash(&bytes);
    let block = json!({"type":"image","mimeType":mime,"data":STANDARD.encode(&bytes)});
    entry["uri"] = json!(format!("media:{hash}"));
    blobs.push(Blob { hash, mime, bytes });
    Ok((block, entry))
}
