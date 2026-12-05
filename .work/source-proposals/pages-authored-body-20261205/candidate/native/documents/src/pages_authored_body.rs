//! Raw Pages body fields in a single framed `Index/Document.iwa` member.
//!
//! Proposed child of `iwork_framing`. The caller selects the unique package
//! member and supplies the archive produced by `decode_iwa` and its context.
//! This scope uses local object identities. Package-wide identity and revision
//! resolution, rendered visibility, and text attributes are outside its scope.
//! Stored text can contain change-tracked content and attachment markers.
//! Message versions, dependency lists, and `FieldInfo` compatibility rules
//! remain opaque. Only the envelopes for the selected objects are interpreted.
//!
//! Schema and type IDs: obriensp/iWorkFileFormat at
//! 8575e441beaaaa56f480fdd91721f5bb06d07d43, TPArchives.proto,
//! TSPMessages.proto, TSWPArchives.proto, and MessageTypes/{Pages,Common}.json.
//! Root convention: libetonyek PAG5Parser::parseDocument and the Pages graph
//! documented by cupertino-files. Merge/patch fields and body-mode behavior:
//! cupertino-files at 3fe15ebd4ae23ec1d5b9bcb58839a7daed3134ec,
//! proto/current/TSPArchiveMessages.proto and src/pages/document.ts.

use super::{IwaArchive, IwaMessage, IwaObject, Wire};
use crate::{bad, limit, unsupported, Context, Result, TEXT};

const DOCUMENT_MEMBER: &str = "Index/Document.iwa";
const ROOT_ID: u64 = 1;
const DOCUMENT_TYPE: u32 = 10_000;
const SETTINGS_TYPE: u32 = 10_012;
const STORAGE_TYPE: u32 = 2_001;
const MAX_TEXT_FIELDS: usize = 4096;

/// `None` denotes an absent body reference. `Some` contains exactly the
/// ordered field-3 strings, including any empty strings. A resolved storage
/// with no text fields yields `Some` with an empty vector.
pub(crate) fn extract_pages_body<'a>(
    member: &str,
    archive: &'a IwaArchive,
    cx: &mut Context<'_>,
) -> Result<Option<Vec<&'a str>>> {
    cx.check()?;
    if member != DOCUMENT_MEMBER {
        return Err(unsupported("Pages body extraction requires Index/Document.iwa"));
    }

    let root = local_record(archive, ROOT_ID, DOCUMENT_TYPE, cx)?;
    let mut body = None;
    let mut settings = None;
    let mut wire = Wire::new(root);
    while let Some((field, kind)) = wire.field(cx)? {
        match (field, kind) {
            (4, 2) => set_once(&mut body, reference(wire.delimited()?, STORAGE_TYPE, cx)?,
                "Duplicate Pages body reference")?,
            (7, 2) => set_once(&mut settings, reference(wire.delimited()?, SETTINGS_TYPE, cx)?,
                "Duplicate Pages settings reference")?,
            (4 | 7, _) => return Err(bad("Invalid Pages document reference wire kind")),
            _ => wire.skip(kind, cx)?,
        }
    }

    if let Some(id) = settings {
        let payload = local_record(archive, id, SETTINGS_TYPE, cx)?;
        check_body_mode(payload, cx)?;
    }
    let text = body
        .map(|id| {
            let payload = local_record(archive, id, STORAGE_TYPE, cx)?;
            storage_text(payload, cx)
        })
        .transpose()?;
    cx.check()?;
    Ok(text)
}

fn local_record<'a>(
    archive: &'a IwaArchive,
    id: u64,
    expected_type: u32,
    cx: &mut Context<'_>,
) -> Result<&'a [u8]> {
    let mut found = None;
    for object in &archive.objects {
        cx.tick()?;
        // Unrelated records remain opaque. For a matching identity, check
        // the original envelope before using the framer's scalar projection.
        if object.identifier == Some(id) {
            set_once(&mut found, object, "Duplicate Pages object identity")?;
        }
    }
    let object = found.ok_or_else(|| unsupported("Pages object is missing from Index/Document.iwa"))?;
    check_archive_header(archive, object, cx)?;
    let [message] = object.messages.as_slice() else {
        return Err(unsupported("Pages object requires one full payload"));
    };
    if message.type_id != expected_type {
        return Err(unsupported("Unexpected Pages object type"));
    }
    message_header(archive, message, cx)?;
    archive.bytes.get(message.payload.clone()).ok_or_else(|| bad("Invalid Pages payload range"))
}

fn check_archive_header(archive: &IwaArchive, object: &IwaObject, cx: &mut Context<'_>) -> Result<()> {
    let bytes = archive.bytes.get(object.archive_info.clone())
        .ok_or_else(|| bad("Invalid Pages archive header range"))?;
    let mut identifier = None;
    let mut should_merge = None;
    let mut wire = Wire::new(bytes);
    while let Some((field, kind)) = wire.field(cx)? {
        match (field, kind) {
            (1, 0) => set_once(&mut identifier, wire.varint()?, "Duplicate Pages archive identifier")?,
            (2, 2) => wire.skip(kind, cx)?,
            (3, 0) => set_once(&mut should_merge, read_bool(&mut wire)?, "Duplicate Pages merge flag")?,
            (1..=3, _) => return Err(bad("Invalid Pages archive header wire kind")),
            _ => return Err(unsupported("Unknown Pages archive header field")),
        }
    }
    if identifier != object.identifier {
        return Err(bad("Inconsistent Pages archive identifier"));
    }
    if should_merge == Some(true) {
        return Err(unsupported("Merged Pages object records are unsupported"));
    }
    Ok(())
}

fn message_header(archive: &IwaArchive, message: &IwaMessage, cx: &mut Context<'_>) -> Result<()> {
    let bytes = archive.bytes.get(message.message_info.clone())
        .ok_or_else(|| bad("Invalid Pages message header range"))?;
    let mut type_id = None;
    let mut length = None;
    let mut wire = Wire::new(bytes);
    while let Some((field, kind)) = wire.field(cx)? {
        match (field, kind) {
            (1, 0) => set_once(&mut type_id, wire.varint()?, "Duplicate Pages message type")?,
            (3, 0) => set_once(&mut length, wire.varint()?, "Duplicate Pages message length")?,
            (2 | 5 | 6, 0 | 2) | (4, 2) => wire.skip(kind, cx)?,
            (1..=6, _) => return Err(bad("Invalid Pages message header wire kind")),
            (7..=11, _) => return Err(unsupported("Pages patch payloads are unsupported")),
            _ => return Err(unsupported("Unknown Pages message header field")),
        }
    }
    if type_id != Some(u64::from(message.type_id)) || length != Some(message.payload.len() as u64) {
        return Err(bad("Inconsistent Pages message header"));
    }
    Ok(())
}

fn reference(bytes: &[u8], expected_type: u32, cx: &mut Context<'_>) -> Result<u64> {
    let mut id = None;
    let mut declared_type = None;
    let mut is_external = None;
    let mut wire = Wire::new(bytes);
    while let Some((field, kind)) = wire.field(cx)? {
        match (field, kind) {
            (1, 0) => set_once(&mut id, wire.varint()?, "Duplicate Pages reference identifier")?,
            (2, 0) => set_once(&mut declared_type, wire.varint()?, "Duplicate Pages reference type")?,
            (3, 0) => set_once(&mut is_external, read_bool(&mut wire)?, "Duplicate Pages external flag")?,
            (1..=3, _) => return Err(bad("Invalid Pages reference wire kind")),
            _ => return Err(unsupported("Unknown Pages reference field")),
        }
    }
    let id = id.filter(|&id| id != 0).ok_or_else(|| bad("Missing or zero Pages reference identifier"))?;
    if is_external == Some(true) {
        return Err(unsupported("External Pages references are unsupported"));
    }
    if declared_type.is_some_and(|value| value != u64::from(expected_type)) {
        return Err(unsupported("Conflicting Pages reference type"));
    }
    Ok(id)
}

fn check_body_mode(bytes: &[u8], cx: &mut Context<'_>) -> Result<()> {
    let mut body_enabled = None;
    let mut wire = Wire::new(bytes);
    while let Some((field, kind)) = wire.field(cx)? {
        match (field, kind) {
            (1, 0) => set_once(&mut body_enabled, read_bool(&mut wire)?, "Duplicate Pages body setting")?,
            (1, _) => return Err(bad("Invalid Pages body setting wire kind")),
            _ => wire.skip(kind, cx)?,
        }
    }
    if body_enabled == Some(false) {
        return Err(unsupported("Pages document body is disabled"));
    }
    Ok(())
}

fn storage_text<'a>(bytes: &'a [u8], cx: &mut Context<'_>) -> Result<Vec<&'a str>> {
    let mut storage_kind = None;
    let mut fields = Vec::new();
    let mut remaining = TEXT;
    let mut wire = Wire::new(bytes);
    while let Some((field, kind)) = wire.field(cx)? {
        match (field, kind) {
            (1, 0) => set_once(&mut storage_kind, wire.varint()?, "Duplicate Pages storage kind")?,
            (3, 2) => {
                let bytes = wire.delimited()?;
                if fields.len() == MAX_TEXT_FIELDS {
                    return Err(limit("Pages body has too many text fields"));
                }
                remaining = remaining.checked_sub(bytes.len())
                    .ok_or_else(|| limit("Pages body exceeds the text byte limit"))?;
                cx.check()?;
                let text = std::str::from_utf8(bytes).map_err(|_| bad("Invalid UTF-8 in Pages body"))?;
                fields.try_reserve(1).map_err(|_| limit("Pages text field allocation failed"))?;
                fields.push(text);
            }
            (1 | 3, _) => return Err(bad("Invalid Pages storage wire kind")),
            _ => wire.skip(kind, cx)?,
        }
    }
    if storage_kind != Some(0) {
        return Err(unsupported("Pages storage requires explicit BODY kind"));
    }
    Ok(fields)
}

fn read_bool(wire: &mut Wire<'_>) -> Result<bool> {
    match wire.varint()? {
        0 => Ok(false),
        1 => Ok(true),
        _ => Err(bad("Invalid Pages boolean")),
    }
}

fn set_once<T>(slot: &mut Option<T>, value: T, duplicate: &'static str) -> Result<()> {
    if slot.replace(value).is_some() {
        return Err(bad(duplicate));
    }
    Ok(())
}

#[cfg(test)]
#[path = "pages_authored_body_tests.rs"]
mod tests;
