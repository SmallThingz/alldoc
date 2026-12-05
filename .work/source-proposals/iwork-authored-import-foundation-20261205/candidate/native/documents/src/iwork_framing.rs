//! IWA physical framing for a later authored-content importer.
//!
//! Payloads and unconsumed metadata stay byte-exact. No payload schema, text
//! extraction, object relationship, ZIP routing or layout is inferred here.
//! The framing and envelope fields follow obriensp/iWorkFileFormat Docs/index.md
//! and TSPArchiveMessages.proto. Raw Snappy follows google/snappy's
//! format_description.txt. Reference URLs are pinned in the proposal PLAN.json.

use crate::{bad, limit, unsupported, Context, Result, INPUT};
use std::ops::Range;

const MAX_EXPANDED: usize = 32 * 1024 * 1024;
const MAX_CHUNKS: usize = 4096;
const MAX_OBJECTS: usize = 4096;
const MAX_MESSAGES: usize = 16_384;
const MAX_HEADER_BYTES: usize = 256 * 1024;

#[derive(Debug)]
pub(crate) struct IwaArchive {
    pub bytes: Vec<u8>,
    pub objects: Vec<IwaObject>,
}

#[derive(Debug)]
pub(crate) struct IwaObject {
    pub identifier: Option<u64>,
    pub archive_info: Range<usize>,
    pub messages: Vec<IwaMessage>,
}

#[derive(Debug)]
pub(crate) struct IwaMessage {
    pub type_id: u32,
    pub message_info: Range<usize>,
    pub payload: Range<usize>,
}

/// Decode one already-unpacked IWA member using the caller's cumulative budget.
/// The supported IWA chunk kind is zero, with no stream identifier or checksum.
/// Unknown protobuf fields with wire kinds 0, 1, 2 and 5 are skipped. Groups
/// return UNSUPPORTED. Versions and references remain in the retained headers.
pub(crate) fn decode_iwa(input: &[u8], cx: &mut Context<'_>) -> Result<IwaArchive> {
    cx.check()?;
    if input.len() > INPUT {
        return Err(limit("IWA input exceeds 16 MiB"));
    }
    let mut wire = Wire::new(input);
    let mut bytes = Vec::new();
    let mut chunks = 0;
    while wire.position < input.len() {
        cx.check()?;
        if chunks == MAX_CHUNKS {
            return Err(limit("IWA chunk count exceeds its limit"));
        }
        chunks += 1;
        let kind = wire.byte()?;
        let length = wire.little(3)? as usize;
        let chunk = wire.take(length)?;
        if kind != 0 {
            return Err(unsupported("Unsupported IWA chunk kind"));
        }
        inflate_snappy(chunk, &mut bytes, cx)?;
    }
    // An object may straddle any number of compression chunks.
    let mut objects = Vec::new();
    let mut position = 0;
    let mut message_count = 0;
    while position < bytes.len() {
        cx.check()?;
        if objects.len() == MAX_OBJECTS {
            return Err(limit("IWA object count exceeds its limit"));
        }
        let mut prefix = Wire::new(&bytes[position..]);
        let length = size(prefix.varint()?)?;
        if length > MAX_HEADER_BYTES {
            return Err(limit("IWA archive header exceeds its limit"));
        }
        let start = position + prefix.position;
        let end = start.checked_add(length).ok_or_else(|| bad("IWA header range overflow"))?;
        if end > bytes.len() {
            return Err(bad("Truncated IWA archive header"));
        }
        let (object, next) = object(&bytes, start..end, &mut message_count, cx)?;
        objects.try_reserve(1).map_err(|_| limit("IWA object allocation failed"))?;
        objects.push(object);
        position = next;
    }
    cx.check()?;
    Ok(IwaArchive { bytes, objects })
}

fn inflate_snappy(input: &[u8], output: &mut Vec<u8>, cx: &mut Context<'_>) -> Result<()> {
    let mut wire = Wire::new(input);
    let declared = wire.varint()?;
    if wire.position > 5 || declared > u64::from(u32::MAX) {
        return Err(bad("Invalid Snappy decoded-length varint"));
    }
    let declared = size(declared)?;
    if declared > MAX_EXPANDED {
        return Err(limit("IWA decoded chunk exceeds its limit"));
    }
    cx.inflate(declared)?;
    output.try_reserve(declared).map_err(|_| limit("IWA decoded allocation failed"))?;
    let start = output.len();
    let end = start.checked_add(declared).ok_or_else(|| limit("IWA decoded range overflow"))?;
    while wire.position < input.len() {
        cx.tick()?;
        let tag = wire.byte()?;
        match tag & 3 {
            0 => {
                let encoded = usize::from(tag >> 2);
                let length = if encoded < 60 {
                    encoded + 1
                } else {
                    (wire.little(encoded - 59)? as usize).checked_add(1)
                        .ok_or_else(|| bad("Snappy literal length overflow"))?
                };
                if length > end - output.len() {
                    return Err(bad("Snappy literal exceeds declared output"));
                }
                let literal = wire.take(length)?;
                for part in literal.chunks(4096) {
                    cx.check()?;
                    output.extend_from_slice(part);
                }
            }
            kind => {
                let (length, offset) = match kind {
                    1 => (4 + usize::from((tag >> 2) & 7),
                        ((usize::from(tag) & 0xe0) << 3) | usize::from(wire.byte()?)),
                    2 => (1 + usize::from(tag >> 2), wire.little(2)? as usize),
                    3 => (1 + usize::from(tag >> 2), wire.little(4)? as usize),
                    _ => return Err(bad("Invalid Snappy copy kind")),
                };
                if offset == 0 || offset > output.len() - start {
                    return Err(bad("Snappy copy points outside its chunk"));
                }
                if length > end - output.len() {
                    return Err(bad("Snappy copy exceeds declared output"));
                }
                // Every copy is at most 64 bytes. Re-reading the growing output
                // implements overlap, including a one-byte run-length reference.
                cx.check()?;
                for _ in 0..length {
                    let byte = output[output.len() - offset];
                    output.push(byte);
                }
            }
        }
    }
    if output.len() != end {
        return Err(bad("Snappy decoded length does not match its preamble"));
    }
    Ok(())
}

fn object(bytes: &[u8], header: Range<usize>, message_count: &mut usize,
    cx: &mut Context<'_>) -> Result<(IwaObject, usize)> {
    let mut wire = Wire::new(&bytes[header.clone()]);
    let mut identifier = None;
    let mut messages = Vec::new();
    let mut payload = header.end;
    while let Some((field, kind)) = wire.field(cx)? {
        match (field, kind) {
            (1, 0) => identifier = Some(wire.varint()?),
            (2, 2) => {
                if *message_count == MAX_MESSAGES {
                    return Err(limit("IWA message count exceeds its limit"));
                }
                let info = wire.delimited()?;
                let info_end = header.start + wire.position;
                let info_start = info_end - info.len();
                let (type_id, length) = message_info(info, cx)?;
                let end = payload.checked_add(length).ok_or_else(|| bad("IWA payload range overflow"))?;
                if end > bytes.len() {
                    return Err(bad("Truncated IWA message payload"));
                }
                messages.try_reserve(1).map_err(|_| limit("IWA message allocation failed"))?;
                messages.push(IwaMessage { type_id, message_info: info_start..info_end, payload: payload..end });
                payload = end;
                *message_count += 1;
            }
            _ => wire.skip(kind, cx)?,
        }
    }
    Ok((IwaObject { identifier, archive_info: header, messages }, payload))
}

fn message_info(bytes: &[u8], cx: &mut Context<'_>) -> Result<(u32, usize)> {
    let mut wire = Wire::new(bytes);
    let mut type_id = None;
    let mut length = None;
    while let Some((field, kind)) = wire.field(cx)? {
        match (field, kind) {
            (1, 0) => type_id = Some(u32::try_from(wire.varint()?).map_err(|_| bad("IWA message type exceeds uint32"))?),
            (3, 0) => length = Some(u32::try_from(wire.varint()?).map_err(|_| bad("IWA message length exceeds uint32"))?),
            _ => wire.skip(kind, cx)?,
        }
    }
    Ok((type_id.ok_or_else(|| bad("Missing IWA message type"))?,
        length.ok_or_else(|| bad("Missing IWA message length"))? as usize))
}

fn size(value: u64) -> Result<usize> {
    usize::try_from(value).map_err(|_| limit("IWA byte range exceeds platform limits"))
}

struct Wire<'a> {
    bytes: &'a [u8],
    position: usize,
}

impl<'a> Wire<'a> {
    fn new(bytes: &'a [u8]) -> Self { Self { bytes, position: 0 } }

    fn byte(&mut self) -> Result<u8> {
        let byte = *self.bytes.get(self.position).ok_or_else(|| bad("Truncated IWA encoding"))?;
        self.position += 1;
        Ok(byte)
    }

    fn take(&mut self, length: usize) -> Result<&'a [u8]> {
        let end = self.position.checked_add(length).ok_or_else(|| bad("IWA byte range overflow"))?;
        let bytes = self.bytes.get(self.position..end).ok_or_else(|| bad("Truncated IWA byte range"))?;
        self.position = end;
        Ok(bytes)
    }

    fn little(&mut self, length: usize) -> Result<u32> {
        let mut value = 0;
        for (index, byte) in self.take(length)?.iter().enumerate() {
            value |= u32::from(*byte) << (index * 8);
        }
        Ok(value)
    }

    fn varint(&mut self) -> Result<u64> {
        let mut value = 0;
        for index in 0..10 {
            let byte = self.byte()?;
            if index == 9 && byte > 1 {
                return Err(bad("IWA varint exceeds uint64"));
            }
            value |= u64::from(byte & 0x7f) << (index * 7);
            if byte & 0x80 == 0 { return Ok(value); }
        }
        Err(bad("Unterminated IWA varint"))
    }

    fn delimited(&mut self) -> Result<&'a [u8]> {
        let length = size(self.varint()?)?;
        self.take(length)
    }

    fn field(&mut self, cx: &mut Context<'_>) -> Result<Option<(u32, u8)>> {
        if self.position == self.bytes.len() { return Ok(None); }
        cx.tick()?;
        let tag = u32::try_from(self.varint()?).map_err(|_| bad("IWA protobuf tag exceeds uint32"))?;
        let field = tag >> 3;
        let kind = (tag & 7) as u8;
        if field == 0 || kind >= 6 { return Err(bad("Invalid IWA protobuf tag")); }
        Ok(Some((field, kind)))
    }

    fn skip(&mut self, kind: u8, cx: &mut Context<'_>) -> Result<()> {
        cx.check()?;
        match kind {
            0 => { self.varint()?; }
            1 => { self.take(8)?; }
            2 => { self.delimited()?; }
            5 => { self.take(4)?; }
            3 | 4 => return Err(unsupported("IWA protobuf groups are unsupported")),
            _ => return Err(bad("Invalid IWA protobuf wire kind")),
        }
        Ok(())
    }
}

#[cfg(test)]
#[path = "iwork_framing_tests.rs"]
mod tests;
