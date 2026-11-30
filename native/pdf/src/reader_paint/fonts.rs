//! Closed subset of embedded monochrome TrueType resources.
use std::borrow::Cow;
use flate2::{Decompress, FlushDecompress, Status};
use lopdf::{Dictionary, Document, Object, Stream};

const LIMIT: usize = 8 * 1024 * 1024;

struct Copy<'a> {
    src: &'a Document,
    left: usize,
    nodes: usize,
    objects: Vec<Object>,
    first_id: u32,
}

#[derive(Clone, Copy)]
enum Field { Simple, Composite, Cid, Descriptor, System, Encoding, Descendants,
    Name, Integer, Number, String, Numbers, Box, Widths, Differences, Program, Map, Unicode }

impl Copy<'_> {
    fn charge(&mut self, n: usize) -> Option<()> {
        self.left = self.left.checked_sub(n)?;
        Some(())
    }

    fn take(&mut self, obj: &Object, field: Field, depth: usize) -> Option<Object> {
        use Field::*;
        if depth > 16 { return None }
        self.nodes = self.nodes.checked_sub(1)?;
        self.charge(1)?;
        let src = self.src;
        if let Object::Reference(id) = obj {
            let copied = self.take(src.objects.get(id)?, field, depth + 1)?;
            return if matches!(copied, Object::Reference(_)) { Some(copied) } else { self.stage(copied) }
        }
        match (field, obj) {
            (Name, Object::Name(s)) if !s.is_empty() && s.len() <= 127 => self.charge(s.len())?,
            (String, Object::String(s, _)) if s.len() <= 127 => self.charge(s.len())?,
            (Integer | Number, Object::Integer(_)) => (),
            (Number, Object::Real(n)) if n.is_finite() => (),
            (Map, Object::Name(n)) if n == b"Identity" => self.charge(n.len())?,
            (Encoding, Object::Name(n)) if base_encoding(n) => self.charge(n.len())?,
            (Program | Map | Unicode, Object::Stream(stream)) => return self.stream(stream, field),
            (Descendants | Numbers | Box | Widths | Differences, Object::Array(a)) => {
                if a.len() > self.nodes || matches!(field, Descendants) && a.len() != 1
                    || matches!(field, Box) && a.len() != 4 { return None }
                let mut out = Vec::new();
                for item in a {
                    let kind = match field {
                        Descendants => Cid,
                        Widths if matches!(item, Object::Array(_)) => Numbers,
                        Differences if matches!(item, Object::Name(_)) => Name,
                        Differences => Integer,
                        _ => Number,
                    };
                    out.push(self.take(item, kind, depth + 1)?);
                }
                return Some(Object::Array(out))
            }
            (Simple | Composite | Cid | Descriptor | System | Encoding, Object::Dictionary(d)) => {
                let required: &[&[u8]] = match field {
                    Simple => &[b"Type", b"Subtype", b"BaseFont", b"FontDescriptor", b"Widths", b"FirstChar", b"LastChar"],
                    Composite => &[b"Type", b"Subtype", b"BaseFont", b"Encoding", b"DescendantFonts"],
                    Cid => &[b"Type", b"Subtype", b"BaseFont", b"CIDSystemInfo", b"FontDescriptor"],
                    Descriptor => &[b"Type", b"FontName", b"FontFile2"],
                    System => &[b"Registry", b"Ordering", b"Supplement"],
                    _ => &[],
                };
                if !required.iter().all(|key| d.has(key)) { return None }
                let mut out = Dictionary::new();
                for (key, value) in d.iter() {
                    let kind = match (field, key.as_slice()) {
                        (Simple | Composite | Cid | Descriptor | Encoding, b"Type") |
                        (Simple | Composite | Cid, b"Subtype" | b"BaseFont") => Name,
                        (Simple | Cid, b"FontDescriptor") => Descriptor,
                        (Simple, b"Name") => Name,
                        (Simple, b"Encoding") => Encoding,
                        (Simple, b"Widths") => Numbers,
                        (Simple, b"FirstChar" | b"LastChar") => Integer,
                        (Simple | Composite, b"ToUnicode") => Unicode,
                        (Composite, b"Encoding") => Name,
                        (Composite, b"DescendantFonts") => Descendants,
                        (Cid, b"CIDSystemInfo") => System,
                        (Cid, b"CIDToGIDMap") => Map,
                        (Cid, b"DW") => Number,
                        (Cid, b"W") => Widths,
                        (System, b"Registry" | b"Ordering") => String,
                        (System, b"Supplement") => Integer,
                        (Descriptor, b"FontFile2") => Program,
                        (Descriptor, b"FontName" | b"FontStretch") => Name,
                        (Descriptor, b"FontFamily") => String,
                        (Descriptor, b"FontBBox") => Box,
                        (Descriptor, b"Flags") => Integer,
                        (Descriptor, b"Ascent" | b"Descent" | b"CapHeight" | b"ItalicAngle" |
                            b"StemV" | b"StemH" | b"XHeight" | b"Leading" | b"AvgWidth" |
                            b"MaxWidth" | b"MissingWidth" | b"FontWeight") => Number,
                        (Encoding, b"BaseEncoding") => Name,
                        (Encoding, b"Differences") => Differences,
                        _ => return None,
                    };
                    self.charge(key.len())?;
                    out.set(key.clone(), self.take(value, kind, depth + 1)?);
                }
                let name = |key: &[u8]| out.get(key).ok()?.as_name().ok();
                let valid = match field {
                    Simple | Composite | Cid => name(b"Type") == Some(b"Font") && match field {
                        Simple => {
                            let first = out.get(b"FirstChar").ok()?.as_i64().ok()?;
                            let last = out.get(b"LastChar").ok()?.as_i64().ok()?;
                            name(b"Subtype") == Some(b"TrueType") && (0..=255).contains(&first)
                                && (first..=255).contains(&last) && out.get(b"Widths").ok()?.as_array().ok()?.len() == (last-first+1) as usize
                        }
                        Composite => name(b"Subtype") == Some(b"Type0") && name(b"Encoding") == Some(b"Identity-H"),
                        _ => name(b"Subtype") == Some(b"CIDFontType2"),
                    },
                    Descriptor => name(b"Type") == Some(b"FontDescriptor"),
                    Encoding => (!out.has(b"Type") || name(b"Type") == Some(b"Encoding"))
                        && (!out.has(b"BaseEncoding") || base_encoding(name(b"BaseEncoding")?)),
                    _ => true,
                };
                return valid.then_some(Object::Dictionary(out))
            }
            _ => return None,
        }
        Some(obj.clone())
    }

    fn stream(&mut self, stream: &Stream, field: Field) -> Option<Object> {
        let d = &stream.dict;
        if !d.iter().all(|(k,_)| matches!(k.as_slice(), b"Length"|b"Filter")
            || matches!(field, Field::Program) && k == b"Length1") { return None }
        let raw = &stream.content;
        self.charge(raw.len())?;
        if d.has(b"Length") && d.get(b"Length").ok()?.as_i64().ok()? != raw.len() as i64 { return None }
        let data = if d.has(b"Filter") {
            if d.get(b"Filter").ok()?.as_name().ok()? != b"FlateDecode" { return None }
            let mut z = Decompress::new(true);
            let mut decoded = Vec::new();
            let mut block = [0; 8192];
            loop {
                let (i,o) = (z.total_in(), z.total_out());
                let status = z.decompress(&raw[i as usize..], &mut block, FlushDecompress::None).ok()?;
                let n = (z.total_out()-o) as usize;
                self.charge(n)?;
                decoded.extend_from_slice(&block[..n]);
                if status == Status::StreamEnd {
                    if z.total_in() != raw.len() as u64 { return None }
                    break
                }
                if n == 0 && z.total_in() == i { return None }
            }
            Cow::Owned(decoded)
        } else { Cow::Borrowed(raw.as_slice()) };
        match field {
            Field::Program if !outline_font(&data) || d.has(b"Length1")
                && d.get(b"Length1").ok()?.as_i64().ok()? != data.len() as i64 => return None,
            Field::Map if data.len() % 2 != 0 || data.len() > 131072 => return None,
            _ => (),
        }
        if data.is_empty() { return None }
        self.stage(Object::Stream(Stream::new(d.clone(), raw.clone())))
    }

    fn stage(&mut self, obj: Object) -> Option<Object> {
        let id = self.first_id.checked_add(self.objects.len() as u32)?.checked_add(1)?;
        self.objects.push(obj);
        Some(Object::Reference((id,0)))
    }
}

fn base_encoding(n: &[u8]) -> bool {
    matches!(n, b"WinAnsiEncoding" | b"MacRomanEncoding" | b"MacExpertEncoding")
}

fn outline_font(data: &[u8]) -> bool {
    if data.len() < 12 || data.get(..4) != Some(&[0,1,0,0]) { return false }
    let count = u16::from_be_bytes([data[4], data[5]]) as usize;
    let Some(directory) = data.get(12..12+16*count) else { return false };
    let mut outline = false;
    let mut locations = false;
    for record in directory.chunks_exact(16) {
        let offset = u32::from_be_bytes(record[8..12].try_into().unwrap()) as usize;
        let len = u32::from_be_bytes(record[12..16].try_into().unwrap()) as usize;
        if offset > data.len() || len > data.len()-offset { return false }
        match &record[..4] {
            b"glyf" => outline = len > 0,
            b"loca" => locations = len > 0,
            b"COLR"|b"CPAL"|b"CBDT"|b"CBLC"|b"sbix"|b"SVG "|b"EBDT"|b"EBLC"|b"bdat"|b"bloc" => return false,
            _ => (),
        }
    }
    outline && locations
}

pub(super) fn copy_font(src: &Document, dst: &mut Document, obj: &Object, budget: &mut usize) -> Option<Object> {
    let kind = match obj.as_dict().ok()?.get(b"Subtype").ok()?.as_name().ok()? {
        b"TrueType" => Field::Simple,
        b"Type0" => Field::Composite,
        _ => return None,
    };
    let initial = (*budget).min(LIMIT);
    let mut copy = Copy { src, left: initial, nodes: 65536, objects: Vec::new(), first_id: dst.max_id };
    let font = copy.take(obj, kind, 0)?;
    for obj in copy.objects { dst.add_object(obj); }
    *budget -= initial-copy.left;
    Some(font)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_truncated_and_color_directories() {
        assert!(!outline_font(&[0,1,0,0]));
        let mut font = vec![0; 61];
        font[1] = 1;
        font[5] = 3;
        for (i, tag) in [b"glyf", b"loca", b"head"].iter().enumerate() {
            let at = 12+16*i;
            font[at..at+4].copy_from_slice(*tag);
            font[at+11] = 60;
            font[at+15] = 1;
        }
        assert!(outline_font(&font));
        font[44..48].copy_from_slice(b"COLR");
        assert!(!outline_font(&font));
    }

    #[test]
    fn composite_remaps_program_and_rolls_back_on_failure() {
        use lopdf::dictionary;
        let mut src = Document::new();
        let mut dst = Document::new();
        dst.add_object(Object::Null);
        let mut bytes = vec![0; 46];
        bytes[1] = 1;
        bytes[5] = 2;
        bytes[12..16].copy_from_slice(b"glyf");
        bytes[23] = 44;
        bytes[27] = 1;
        bytes[28..32].copy_from_slice(b"loca");
        bytes[39] = 45;
        bytes[43] = 1;
        let program = src.add_object(Stream::new(Dictionary::new(), bytes.clone()));
        let descriptor = src.add_object(dictionary! {
            "Type" => "FontDescriptor", "FontName" => "Example", "FontFile2" => program
        });
        let cid = src.add_object(dictionary! {
            "Type" => "Font", "Subtype" => "CIDFontType2", "BaseFont" => "Example",
            "CIDSystemInfo" => dictionary! {
                "Registry" => Object::string_literal("Adobe"),
                "Ordering" => Object::string_literal("Identity"), "Supplement" => 0
            },
            "FontDescriptor" => descriptor
        });
        let font = Object::Dictionary(dictionary! {
            "Type" => "Font", "Subtype" => "Type0", "BaseFont" => "Example",
            "Encoding" => "Identity-H", "DescendantFonts" => vec![Object::Reference(cid)]
        });
        let mut budget = LIMIT;
        let mut invalid = font.clone();
        invalid.as_dict_mut().unwrap().set("Extra", Object::Null);
        assert!(copy_font(&src, &mut dst, &invalid, &mut budget).is_none());
        assert_eq!((dst.max_id, budget), (1, LIMIT));
        let copied = copy_font(&src, &mut dst, &font, &mut budget).unwrap();
        let descendants = copied.as_dict().unwrap().get(b"DescendantFonts").unwrap().as_array().unwrap();
        let cid = dst.get_dictionary(descendants[0].as_reference().unwrap()).unwrap();
        let desc = dst.get_dictionary(cid.get(b"FontDescriptor").unwrap().as_reference().unwrap()).unwrap();
        let new_id = desc.get(b"FontFile2").unwrap().as_reference().unwrap();
        assert_ne!(new_id, program);
        assert_eq!(dst.get_object(new_id).unwrap().as_stream().unwrap().content, bytes);
        assert!(budget < LIMIT);
    }
}
