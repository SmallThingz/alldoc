//! Read-only BIFF8 sparse cells over bounded CFB. No dense grid allocation.
use crate::package::{u16le, u32le};
use crate::{Context, Document, Result, TEXT, bad, encrypted, limit, unsupported};
use std::{
    cell::Cell,
    collections::BTreeSet,
    io::{self, Cursor, Read, Seek, SeekFrom},
};
struct Guarded<'a, 'b, 'c> {
    inner: Cursor<&'a [u8]>,
    cx: &'b mut Context<'c>,
    calls: usize,
    limited: &'b Cell<bool>,
}
impl Guarded<'_, '_, '_> {
    fn poll(&mut self) -> io::Result<()> {
        self.calls += 1;
        if self.calls > 2_000_000 {
            self.limited.set(true);
            return Err(io::Error::other("CFB work limit"));
        }
        if self.calls % 128 == 0 {
            self.cx
                .check()
                .map_err(|_| io::Error::other("CFB cancelled"))?;
        }
        Ok(())
    }
}
impl Read for Guarded<'_, '_, '_> {
    fn read(&mut self, b: &mut [u8]) -> io::Result<usize> {
        self.poll()?;
        self.inner.read(b)
    }
}
impl Seek for Guarded<'_, '_, '_> {
    fn seek(&mut self, p: SeekFrom) -> io::Result<u64> {
        self.poll()?;
        self.inner.seek(p)
    }
}
pub fn parse(input: &[u8], picker: bool, cx: &mut Context) -> Result<Document> {
    let limited = Cell::new(false);
    let result = (|| {
        let reader = Guarded {
            inner: Cursor::new(input),
            cx,
            calls: 0,
            limited: &limited,
        };
        let mut file = cfb::OpenOptions::new()
            // Compatibility validation accepts LibreOffice's adjacent red directory
            // nodes. cfb still checks sector ranges, cycles and directory ownership;
            // Guarded enforces independent I/O work and cancellation limits.
            .max_buffer_size(16384)
            .open_with(reader)
            .map_err(|_| bad("Malformed compound document"))?;
        if file.is_stream("/EncryptedPackage") {
            return Err(encrypted());
        }
        let name = if file.is_stream("/Workbook") {
            "/Workbook"
        } else if file.is_stream("/Book") {
            "/Book"
        } else if file.is_stream("/PowerPoint Document") {
            "/PowerPoint Document"
        } else if file.is_stream("/WordDocument") {
            "/WordDocument"
        } else {
            return Err(unsupported("This legacy Office format is unsupported"));
        };
        let mut read = |name: &str| -> Result<Vec<u8>> {
            let size = file
                .entry(name)
                .map_err(|_| bad("Missing legacy document stream"))?
                .len();
            if size > 8 * 1024 * 1024 {
                return Err(limit("Legacy document stream exceeds 8 MiB"));
            }
            let mut stream = file
                .open_stream(name)
                .map_err(|_| bad("Malformed legacy document stream"))?;
            let mut bytes = vec![];
            stream
                .by_ref()
                .take(8 * 1024 * 1024 + 1)
                .read_to_end(&mut bytes)
                .map_err(|_| bad("Truncated legacy document stream"))?;
            if bytes.len() as u64 != size {
                return Err(bad("Truncated legacy document stream"));
            }
            Ok(bytes)
        };
        let bytes = read(name)?;
        let other = if name == "/WordDocument" {
            let flags = u16le(&bytes, 10)?;
            if flags & 0x8100 != 0 {
                return Err(encrypted());
            }
            read(if flags & 0x200 != 0 {
                "/1Table"
            } else {
                "/0Table"
            })?
        } else if name == "/PowerPoint Document" {
            read("/Current User")?
        } else {
            vec![]
        };
        Ok((name, bytes, other))
    })();
    cx.check()?;
    if limited.get() {
        return Err(limit("Compound document work limit exceeded"));
    }
    let (name, bytes, other) = result?;
    match name {
        "/WordDocument" => crate::binary_word::parse(&bytes, &other, cx),
        "/PowerPoint Document" => crate::binary_ppt::parse(&bytes, &other, picker, cx),
        _ => workbook(&bytes, picker, cx),
    }
}
fn record(bytes: &[u8], offset: usize) -> Result<(u16, &[u8], usize)> {
    let kind = u16le(bytes, offset)?;
    let size = u16le(bytes, offset + 2)? as usize;
    if size > 8224 {
        return Err(bad("BIFF8 record exceeds 8224 bytes"));
    }
    let end = offset + 4 + size;
    let data = bytes
        .get(offset + 4..end)
        .ok_or_else(|| bad("Truncated BIFF record"))?;
    Ok((kind, data, end))
}
fn string(bytes: &[u8], len: usize, wide: bool) -> Result<String> {
    let n = len
        .checked_mul(if wide { 2 } else { 1 })
        .ok_or_else(|| bad("Invalid BIFF string length"))?;
    let b = bytes.get(..n).ok_or_else(|| bad("Truncated BIFF string"))?;
    if wide {
        crate::utf16(b)
    } else {
        Ok(b.iter().map(|b| char::from(*b)).collect())
    }
}
struct Segments<'a> {
    parts: Vec<&'a [u8]>,
    part: usize,
    pos: usize,
}
impl Segments<'_> {
    fn byte(&mut self) -> Result<u8> {
        while self.part < self.parts.len() && self.pos == self.parts[self.part].len() {
            self.part += 1;
            self.pos = 0;
        }
        let b = *self
            .parts
            .get(self.part)
            .and_then(|p| p.get(self.pos))
            .ok_or_else(|| bad("Truncated BIFF string table"))?;
        self.pos += 1;
        Ok(b)
    }
    fn u16(&mut self) -> Result<u16> {
        Ok(u16::from_le_bytes([self.byte()?, self.byte()?]))
    }
    fn u32(&mut self) -> Result<u32> {
        Ok(u32::from_le_bytes([
            self.byte()?,
            self.byte()?,
            self.byte()?,
            self.byte()?,
        ]))
    }
    fn skip(&mut self, n: usize) -> Result<()> {
        for _ in 0..n {
            self.byte()?;
        }
        Ok(())
    }
    fn chars(&mut self, n: usize, mut wide: bool) -> Result<String> {
        let mut units = Vec::with_capacity(n);
        for _ in 0..n {
            if self.parts.get(self.part).map(|p| p.len()) == Some(self.pos) {
                self.part += 1;
                self.pos = 0;
                let flag = self.byte()?;
                if flag > 1 {
                    return Err(bad("Invalid BIFF string continuation"));
                }
                wide = flag == 1;
            }
            if wide {
                let part = self
                    .parts
                    .get(self.part)
                    .ok_or_else(|| bad("Truncated BIFF string"))?;
                if part.len().saturating_sub(self.pos) < 2 {
                    return Err(bad("Split BIFF UTF-16 code unit"));
                }
                units.push(self.u16()?);
            } else {
                units.push(self.byte()? as u16);
            }
        }
        String::from_utf16(&units).map_err(|_| bad("Invalid BIFF Unicode"))
    }
}
fn sst(parts: Vec<&[u8]>, cx: &mut Context) -> Result<Vec<String>> {
    let mut s = Segments {
        parts,
        part: 0,
        pos: 0,
    };
    let _total = s.u32()?;
    let unique = s.u32()? as usize;
    if unique > 65536 {
        return Err(limit("Legacy shared string count exceeds bounds"));
    }
    let mut out = vec![];
    let mut bytes = 0usize;
    for _ in 0..unique {
        cx.tick()?;
        let n = s.u16()? as usize;
        let flags = s.byte()?;
        if flags & !13 != 0 {
            return Err(bad("Invalid BIFF Unicode flags"));
        }
        let runs = if flags & 8 != 0 { s.u16()? as usize } else { 0 };
        let ext = if flags & 4 != 0 { s.u32()? as usize } else { 0 };
        if ext > 8 * 1024 * 1024 {
            return Err(limit("BIFF extension exceeds bounds"));
        }
        let text = s.chars(n, flags & 1 != 0)?;
        bytes += text.len();
        if bytes > 8 * 1024 * 1024 {
            return Err(limit("Legacy shared strings exceed bounds"));
        }
        out.push(text);
        s.skip(runs * 4 + ext)?;
    }
    Ok(out)
}
fn rk(n: u32) -> String {
    let mut f = if n & 2 != 0 {
        ((n as i32) >> 2) as f64
    } else {
        f64::from_bits(((n & !3) as u64) << 32)
    };
    if n & 1 != 0 {
        f /= 100.0;
    }
    f.to_string()
}
fn number(bytes: &[u8]) -> Result<String> {
    let b: [u8; 8] = bytes
        .get(..8)
        .ok_or_else(|| bad("Truncated numeric cell"))?
        .try_into()
        .unwrap();
    let n = f64::from_le_bytes(b);
    if !n.is_finite() {
        return Err(bad("Invalid numeric cell"));
    }
    Ok(n.to_string())
}
fn workbook(bytes: &[u8], picker: bool, cx: &mut Context) -> Result<Document> {
    let (kind, bof, _) = record(bytes, 0)?;
    if kind != 0x0809 || u16le(bof, 0)? != 0x0600 {
        return Err(unsupported("Only BIFF8 XLS workbooks are supported"));
    }
    if u16le(bof, 2)? != 0x0005 {
        return Err(bad("Invalid workbook globals"));
    }
    let mut pos = 0;
    let mut sheets = vec![];
    let mut shared = vec![];
    let mut ended = false;
    while pos < bytes.len() {
        cx.tick()?;
        let (kind, data, end) = record(bytes, pos)?;
        pos = end;
        match kind {
            0x002f => return Err(encrypted()),
            0x0085 => {
                if sheets.len() == 4096 {
                    return Err(limit("Too many legacy sheets"));
                }
                let offset = u32le(data, 0)? as usize;
                let kind = *data
                    .get(5)
                    .ok_or_else(|| bad("Truncated sheet reference"))?;
                let n = *data.get(6).ok_or_else(|| bad("Truncated sheet name"))? as usize;
                let flag = *data.get(7).ok_or_else(|| bad("Truncated sheet name"))?;
                if flag > 1 {
                    return Err(bad("Invalid sheet name flags"));
                }
                let name = string(&data[8..], n, flag != 0)?;
                // MS-XLS 2.4.28 BoundSheet8: hsState is only the low two bits;
                // dt (sheet type) is the *next* byte. The six unused bits are ignored.
                sheets.push((offset, kind, data[4] & 3, name));
            }
            0x00fc => {
                let mut parts = vec![data];
                while pos < bytes.len() {
                    let (k, d, e) = record(bytes, pos)?;
                    if k != 0x003c {
                        break;
                    }
                    cx.tick()?;
                    parts.push(d);
                    pos = e;
                }
                shared = sst(parts, cx)?;
            }
            0x000a => {
                ended = true;
                break;
            }
            _ => {}
        }
    }
    if !ended {
        return Err(bad("Missing workbook globals end"));
    }
    let mut doc = Document::new("XLS");
    doc.warn("BIFF8 cells show stored values; formats, charts, macros and formula calculation are omitted.");
    if sheets.len() > 64 {
        doc.truncated = true;
    }
    // Keep logical tab order. Use physical offsets only to bound each picker read:
    // a missing EOF must not let a visible tab consume a neighbouring hidden tab.
    let mut physical_starts = Vec::new();
    if picker {
        doc.warn("Tabs marked hidden or very hidden are omitted; hidden rows and columns are not filtered.");
        for (offset, _, state, _) in &sheets {
            if *state == 3 {
                return Err(bad("Invalid BIFF worksheet visibility"));
            }
            if *offset < pos || *offset >= bytes.len() {
                return Err(bad("Invalid BIFF sheet offset"));
            }
            physical_starts.push(*offset);
        }
        physical_starts.sort_unstable();
        if physical_starts.windows(2).any(|pair| pair[0] == pair[1]) {
            return Err(bad("Multiple BIFF tabs reference the same sheet"));
        }
        physical_starts.push(bytes.len());
    }
    for (index, (offset, kind, state, name)) in sheets.into_iter().take(64).enumerate() {
        let emit = !picker || state == 0;
        if kind != 0 {
            if emit {
                doc.warn("Non-worksheet legacy sheets are omitted.");
                if picker { doc.truncated = true; }
            }
            continue;
        }
        let section = if emit { doc.section(&name, "sheet") } else { None };
        let end = if picker {
            if let Some(s) = section {
                // At most 64 original tabs visited, including chart and hidden tabs.
                doc.sections[s].source_ordinal = (index + 1) as u16;
            }
            physical_starts[physical_starts.partition_point(|&start| start <= offset)]
        } else {
            bytes.len()
        };
        // None validates (including FILEPASS and record limits) without publishing
        // the hidden tab's name, cells, formula warnings, or a truncation signal.
        sheet(&bytes[..end], offset, &shared, &mut doc, section, cx)?;
    }
    Ok(doc)
}
fn sheet(
    bytes: &[u8],
    offset: usize,
    shared: &[String],
    doc: &mut Document,
    section: Option<usize>,
    cx: &mut Context,
) -> Result<()> {
    let (kind, bof, _) = record(bytes, offset)?;
    if kind != 0x0809 || u16le(bof, 0)? != 0x0600 || u16le(bof, 2)? != 0x0010 {
        return Err(bad("Invalid BIFF worksheet start"));
    }
    let mut pos = offset;
    let mut seen = BTreeSet::new();
    let mut pending = None;
    let mut count = 0;
    while pos < bytes.len() {
        cx.tick()?;
        let (kind, data, end) = record(bytes, pos)?;
        pos = end;
        if kind == 0x000a {
            if pending.is_some() {
                return Err(bad("Missing formula string value"));
            }
            return Ok(());
        }
        if kind == 0x002f {
            return Err(encrypted());
        }
        if kind == 0x0207 {
            if let Some((r, c)) = pending.take() {
                let n = u16le(data, 0)? as usize;
                let flag = *data.get(2).ok_or_else(|| bad("Truncated formula string"))?;
                if flag > 1 {
                    return Err(unsupported("Rich formula string variant is unsupported"));
                }
                let mut parts = vec![&data[3..]];
                while pos < bytes.len() {
                    let (kind, data, end) = record(bytes, pos)?;
                    if kind != 0x003c {
                        break;
                    }
                    cx.tick()?;
                    parts.push(data);
                    pos = end;
                }
                let value = Segments { parts, part: 0, pos: 0 }.chars(n, flag == 1)?;
                count += 1;
                if count > 8192 {
                    return Err(limit("Legacy cell record limit exceeded"));
                }
                if !seen.insert((r, c)) {
                    return Err(bad("Duplicate legacy cell"));
                }
                if section.is_some() { doc.push(section, "cell", &value, r, c, 0); }
            }
            continue;
        }
        if !matches!(
            kind,
            0x00fd | 0x0203 | 0x027e | 0x00bd | 0x0205 | 0x0006 | 0x0204
        ) {
            continue;
        }
        let r = u16le(data, 0)? as i32;
        let c = u16le(data, 2)? as i32;
        if c > 255 {
            return Err(bad("BIFF column out of range"));
        }
        if kind == 0x0006 && section.is_some() {
            doc.warn("Formula cells show saved values; formulas are not recalculated.");
        }
        // Keep validation independent of visibility and of the retained text budget.
        // LABELSST borrows the decoded entry; only Document::push owns a retained prefix.
        let mut emit = |col: i32, text: &str| -> Result<()> {
            count += 1;
            if count > 8192 {
                return Err(limit("Legacy cell record limit exceeded"));
            }
            if !seen.insert((r, col)) {
                return Err(bad("Duplicate legacy cell"));
            }
            if text.len() > TEXT {
                return Err(limit("Legacy cell text exceeds bounds"));
            }
            if section.is_some() { doc.push(section, "cell", text, r, col, 0); }
            Ok(())
        };
        match kind {
            0x00fd => {
                let i = u32le(data, 6)? as usize;
                emit(c, shared.get(i).ok_or_else(|| bad("Invalid legacy shared string index"))?)?;
            }
            0x0203 => emit(c, &number(data.get(6..).ok_or_else(|| bad("Truncated number"))?)?)?,
            0x027e => emit(c, &rk(u32le(data, 6)?))?,
            0x00bd => {
                let last = u16le(
                    data,
                    data.len()
                        .checked_sub(2)
                        .ok_or_else(|| bad("Invalid MULRK"))?,
                )? as i32;
                if last < c || last > 255 || data.len() != 6 + 6 * (last - c + 1) as usize {
                    return Err(bad("Invalid MULRK cell range"));
                }
                // The checked extent covers every RK before any cell is emitted.
                for col in c..=last {
                    emit(col, &rk(u32le(data, 6 + 6 * (col - c) as usize)?))?;
                }
            }
            0x0205 => {
                let v = *data.get(6).ok_or_else(|| bad("Truncated boolean cell"))?;
                let error = *data.get(7).ok_or_else(|| bad("Truncated boolean cell"))?;
                if error == 0 {
                    emit(c, match v {
                        0 => "FALSE", 1 => "TRUE", _ => return Err(bad("Invalid boolean value")),
                    })?;
                } else {
                    emit(c, &format!("#ERROR({v})"))?;
                }
            }
            0x0204 => {
                let n = u16le(data, 6)? as usize;
                let flag = *data.get(8).ok_or_else(|| bad("Truncated label"))?;
                if flag > 1 {
                    return Err(unsupported("Rich legacy LABEL variant is unsupported"));
                }
                emit(c, &string(&data[9..], n, flag == 1)?)?;
            }
            0x0006 => {
                if data.get(12..14) == Some(&[255, 255]) {
                    match data.get(6) {
                        Some(0) => pending = Some((r, c)),
                        Some(1) => emit(c, if data.get(8) == Some(&0) { "FALSE" } else { "TRUE" })?,
                        Some(2) => emit(c, &format!("#ERROR({})", data[8]))?,
                        Some(3) => {}
                        _ => return Err(bad("Invalid formula result")),
                    }
                } else {
                    emit(c, &number(data.get(6..).ok_or_else(|| bad("Truncated formula"))?)?)?;
                }
            }
            _ => {}
        }
    }
    Err(bad("Missing BIFF worksheet end"))
}

#[cfg(test)]
mod regression_tests {
    use super::*;
    fn record(kind: u16, body: &[u8]) -> Vec<u8> {
        let mut out = Vec::from(kind.to_le_bytes());
        out.extend_from_slice(&(body.len() as u16).to_le_bytes());
        out.extend_from_slice(body);
        out
    }
    fn bof(kind: u16) -> Vec<u8> {
        let mut body = vec![0; 16];
        body[..2].copy_from_slice(&0x0600u16.to_le_bytes());
        body[2..4].copy_from_slice(&kind.to_le_bytes());
        record(0x0809, &body)
    }
    fn cached(row: u16, col: u16, text: &str) -> Vec<u8> {
        let utf: Vec<u16> = text.encode_utf16().collect();
        let mut tokens = vec![0x17, utf.len() as u8, 1];
        for unit in &utf {
            tokens.extend_from_slice(&unit.to_le_bytes());
        }
        let mut formula = vec![0; 22];
        formula[..2].copy_from_slice(&row.to_le_bytes());
        formula[2..4].copy_from_slice(&col.to_le_bytes());
        formula[12..14].fill(255);
        formula[20..22].copy_from_slice(&(tokens.len() as u16).to_le_bytes());
        formula.extend_from_slice(&tokens);
        let mut string = Vec::from((utf.len() as u16).to_le_bytes());
        string.push(1);
        for unit in utf {
            string.extend_from_slice(&unit.to_le_bytes());
        }
        let mut out = record(0x0006, &formula);
        out.extend(record(0x0207, &string));
        out
    }
    fn numeric(row: u16, col: u16) -> Vec<u8> {
        let mut body = Vec::from(row.to_le_bytes());
        body.extend_from_slice(&col.to_le_bytes());
        body.extend_from_slice(&0u16.to_le_bytes());
        body.extend_from_slice(&7f64.to_le_bytes());
        record(0x0203, &body)
    }
    fn workbook_bytes(cells: &[u8]) -> Vec<u8> {
        let mut bytes = bof(5);
        let offset = (bytes.len() + 13 + 4) as u32;
        let mut bound = Vec::from(offset.to_le_bytes());
        bound.extend_from_slice(&[0, 0, 1, 0, b'S']);
        bytes.extend(record(0x0085, &bound));
        bytes.extend(record(0x000a, &[]));
        bytes.extend(bof(0x0010));
        bytes.extend_from_slice(cells);
        bytes.extend(record(0x000a, &[]));
        bytes
    }
    fn parse_cells(cells: &[u8]) -> Result<Document> {
        let bytes = workbook_bytes(cells);
        let mut cancel = || false;
        workbook(&bytes, false, &mut Context::new(&mut cancel))
    }
    fn compound_workbook(
        version: cfb::Version,
        name: &str,
        contents: &[u8],
        stream_len: u64,
    ) -> Vec<u8> {
        use std::io::Write;
        assert!(stream_len >= contents.len() as u64);
        let mut compound = cfb::CompoundFile::create_with_version(
            version,
            Cursor::new(Vec::new()),
        ).unwrap();
        {
            let mut stream = compound.create_stream(name).unwrap();
            stream.write_all(contents).unwrap();
            stream.set_len(stream_len).unwrap();
            stream.flush().unwrap();
        }
        compound.flush().unwrap();
        compound.into_inner().into_inner()
    }
    #[test]
    fn picker_biff8_real_workbook_honours_only_the_two_state_bits() {
        let guide = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.xls");
        let mut cfb = cfb::OpenOptions::new().open_with(Cursor::new(guide.as_slice())).unwrap();
        let mut bytes = Vec::new();
        cfb.open_stream("/Workbook").unwrap().read_to_end(&mut bytes).unwrap();
        // Change only hsState in the original LibreOffice workbook stream; keep
        // its BoundSheet offset, SST and twelve addressed cells intact.
        let mut pos = 0;
        let state_at = loop {
            let (kind, _, next) = super::record(&bytes, pos).unwrap();
            if kind == 0x0085 { break pos + 4 + 4; }
            assert_ne!(kind, 0x000a);
            pos = next;
        };
        assert_eq!(bytes[state_at], 0);
        for state in [0, 1, 2, 0xfc, 0xfd, 0xfe, 0xff] {
            bytes[state_at] = state;
            let input = compound_workbook(cfb::Version::V3, "/Workbook", &bytes, bytes.len() as u64);
            let normal = crate::preview(&input, "", &mut || false).unwrap();
            let [sheet] = normal.sections.as_slice() else { panic!("ordinary worksheet missing") };
            assert_eq!(sheet.source_ordinal(), None);
            assert_eq!(sheet.title, "Reading plan");
            assert_eq!(sheet.blocks.len(), 12);
            assert!(sheet.blocks.iter().any(|b| (b.row, b.column, b.text.as_str()) == (3, 2, "Saved")));

            // L's OOXML-only API must not silently acquire BIFF filtering.
            let ooxml_only = crate::preview_omitting_hidden_ooxml(&input, &mut || false).unwrap();
            assert_eq!(ooxml_only.sections.len(), 1);
            assert_eq!(ooxml_only.sections[0].source_ordinal(), None);
            let picker = crate::preview_for_picker(&input, &mut || false);
            if state == 0xff {
                assert_eq!(picker.unwrap_err().code, "MALFORMED");
                continue;
            }
            let picker = picker.unwrap();
            assert!(!picker.truncated);
            if state & 3 == 0 {
                let [tab] = picker.sections.as_slice() else { panic!("visible worksheet missing") };
                assert_eq!((tab.source_ordinal(), tab.title.as_str()), (Some(1), "Reading plan"));
                assert!(tab.blocks.iter().map(|b| (b.row, b.column, &b.text))
                    .eq(sheet.blocks.iter().map(|b| (b.row, b.column, &b.text))));
            } else {
                assert!(picker.sections.is_empty());
            }
        }
    }

    // Real BIFF8 BOFs, directory, cell records and EOFs. Deliberately reverse
    // physical substream order: the order of BoundSheet8 records numbers tabs.
    fn tab_book(tabs: &[(u8, u8)], payload: impl Fn(usize) -> Vec<u8>) -> Vec<u8> {
        let mut globals = bof(5);
        let mut streams = Vec::new();
        let base = globals.len() + 15 * tabs.len() + 4; // 3-byte tab names
        let mut offsets = vec![0u32; tabs.len()];
        for i in (0..tabs.len()).rev() {
            offsets[i] = (base + streams.len()) as u32;
            streams.extend(bof(if tabs[i].1 == 2 { 0x0020 } else { 0x0010 }));
            streams.extend(payload(i));
            streams.extend(record(0x000a, &[]));
        }
        for (i, &(state, kind)) in tabs.iter().enumerate() {
            let mut entry = Vec::from(offsets[i].to_le_bytes());
            entry.extend_from_slice(&[state, kind, 3, 0]);
            entry.extend_from_slice(format!("S{i:02}").as_bytes());
            globals.extend(record(0x0085, &entry));
        }
        globals.extend(record(0x000a, &[]));
        globals.extend(streams);
        globals
    }

    #[test]
    fn hidden_and_nonworksheet_biff_tabs_still_count_in_picker_ordinals() {
        let bytes = tab_book(&[(1, 0), (0, 2), (0, 0), (2, 0), (0, 0)], |i| numeric(i as u16, 2));
        let doc = workbook(&bytes, true, &mut Context::new(&mut || false)).unwrap();
        assert!(doc.sections.iter().map(|s| (s.source_ordinal(), s.title.as_str(), s.blocks[0].row))
            .eq([(Some(3), "S02", 2), (Some(5), "S04", 4)]));
        assert!(doc.truncated); // visible chart tab not represented
        let normal = workbook(&bytes, false, &mut Context::new(&mut || false)).unwrap();
        assert!(normal.sections.iter().map(|s| (s.source_ordinal(), s.title.as_str()))
            .eq([(None, "S00"), (None, "S02"), (None, "S03"), (None, "S04")]));
        assert!(!normal.truncated);
    }

    #[test]
    fn hidden_biff_tabs_do_not_suppress_errors_or_expand_the_64_tab_budget() {
        let filepass = tab_book(&[(1, 0)], |_| record(0x002f, &[]));
        assert_eq!(workbook(&filepass, true, &mut Context::new(&mut || false)).unwrap_err().code, "ENCRYPTED");

        let mut bytes = tab_book(&[(0, 0), (2, 0)], |i| numeric(i as u16, 0));
        let entry = bof(5).len() + 4;
        let offset = u32le(&bytes, entry + 15).unwrap();
        bytes[entry..entry + 4].copy_from_slice(&offset.to_le_bytes());
        assert_eq!(workbook(&bytes, true, &mut Context::new(&mut || false)).unwrap_err().code, "MALFORMED");

        // Missing EOF in the visible stream immediately before a hidden one:
        // a bare scan to the end of the workbook would emit the hidden cells.
        let mut unterminated = tab_book(&[(1, 0), (0, 0)], |i| numeric(i as u16, 0));
        let hidden_start = u32le(&unterminated, entry).unwrap() as usize;
        assert_eq!(&unterminated[hidden_start - 4..hidden_start], &[10, 0, 0, 0]);
        unterminated[hidden_start - 4] = 0xff;
        assert_eq!(workbook(&unterminated, true, &mut Context::new(&mut || false)).unwrap_err().code, "MALFORMED");

        let mut tabs = [(2, 0); 65];
        tabs[64] = (0, 0);
        let bytes = tab_book(&tabs, |i| numeric(i as u16, 0));
        let doc = workbook(&bytes, true, &mut Context::new(&mut || false)).unwrap();
        assert!(doc.truncated && doc.sections.is_empty());
    }

    #[test]
    fn repeated_labelsst_validates_hidden_tabs_and_preserves_hidden_row_cells() {
        fn label(row: u16, col: u16, index: u32) -> Vec<u8> {
            let mut body = [0; 10]; // row, column, XF, zero-based SST index
            body[..2].copy_from_slice(&row.to_le_bytes());
            body[2..4].copy_from_slice(&col.to_le_bytes());
            body[6..].copy_from_slice(&index.to_le_bytes());
            record(0x00fd, &body)
        }
        let long = "0123456789abcdef".repeat(256); // one 4096-byte compressed SST entry
        let fixture = |hidden: u16, last_index: u32, duplicate: bool| {
            let mut book = tab_book(&[(1, 0), (0, 0)], |tab| {
                if tab == 0 {
                    let mut cells = Vec::new();
                    for row in 0..hidden {
                        let last = row + 1 == hidden;
                        cells.extend(label(if last && duplicate { 0 } else { row }, 0,
                                           if last { last_index } else { 0 }));
                    }
                    return cells;
                }
                let mut row = [0; 16]; // BIFF8 ROW: rw=7, [colMic,colMac)=[2,6)
                row[..8].copy_from_slice(&[7, 0, 2, 0, 6, 0, 255, 0]);
                row[12..14].copy_from_slice(&0x0120u16.to_le_bytes()); // fDyZero + reserved bit 8
                let mut cells = record(0x0208, &row);
                for (r, c) in [(7, 2), (7, 5), (9, 1)] { cells.extend(label(r, c, 0)); }
                cells
            });
            let mut sst = Vec::from((u32::from(hidden) + 3).to_le_bytes());
            sst.extend(1u32.to_le_bytes()); // unique
            sst.extend((long.len() as u16).to_le_bytes());
            sst.push(0); // compressed characters
            sst.extend_from_slice(long.as_bytes());
            let extra = record(0x00fc, &sst);
            // Insert SST before the globals EOF; relocate both BoundSheet8 stream offsets.
            let mut pos = bof(5).len();
            for _ in 0..2 {
                let (kind, data, next) = super::record(&book, pos).unwrap();
                assert_eq!(kind, 0x0085);
                let offset = u32le(data, 0).unwrap() + extra.len() as u32;
                book[pos + 4..pos + 8].copy_from_slice(&offset.to_le_bytes());
                pos = next;
            }
            assert_eq!(super::record(&book, pos).unwrap().0, 0x000a);
            drop(book.splice(pos..pos, extra));
            compound_workbook(cfb::Version::V3, "/Workbook", &book, book.len() as u64)
        };
        let expected = [(7, 2), (7, 5), (9, 1)].map(|(r, c)| (r, c, long.as_str()));
        let input = fixture(3, 0, false);
        let ordinary = crate::preview(&input, "shared.xls", &mut || false).unwrap();
        let [hidden, visible] = ordinary.sections.as_slice() else { panic!("expected both tabs") };
        assert!(!ordinary.truncated);
        assert_eq!((hidden.title.as_str(), visible.title.as_str()), ("S00", "S01"));
        assert!(hidden.blocks.iter().map(|b| (b.row, b.column, b.text.as_str()))
            .eq((0..3).map(|r| (r, 0, long.as_str()))));
        assert!(visible.blocks.iter().map(|b| (b.row, b.column, b.text.as_str())).eq(expected));

        // At the hidden sheet's record limit, its cells still consume no output budget.
        let at_limit = fixture(8192, 0, false);
        for bytes in [&input, &at_limit] {
            let picker = crate::preview_for_picker(bytes, &mut || false).unwrap();
            let [tab] = picker.sections.as_slice() else { panic!("expected only the visible tab") };
            assert!(!picker.truncated);
            assert_eq!((tab.source_ordinal(), tab.title.as_str()), (Some(2), "S01"));
            assert!(tab.blocks.iter().map(|b| (b.row, b.column, b.text.as_str())).eq(expected));
        }
        let capped = crate::preview(&at_limit, "shared.xls", &mut || false).unwrap();
        let [first, second] = capped.sections.as_slice() else { panic!("expected both tabs") };
        assert!(capped.truncated && second.blocks.is_empty());
        assert!(first.blocks.iter().map(|b| (b.row, b.column, b.text.as_str()))
            .eq((0..TEXT.div_ceil(long.len())).map(|r| {
                let len = (TEXT - r * long.len()).min(long.len());
                (r as i32, 0, &long[..len])
            })));

        for (count, index, duplicate, code) in [
            (8193, 0, false, "LIMIT"), (3, 0, true, "MALFORMED"), (3, 1, false, "MALFORMED"),
        ] {
            let bytes = fixture(count, index, duplicate);
            assert_eq!(crate::preview_for_picker(&bytes, &mut || false).unwrap_err().code, code);
            assert_eq!(crate::preview(&bytes, "shared.xls", &mut || false).unwrap_err().code, code);
        }
    }

    #[test]
    fn compound_workbooks_preserve_mini_and_regular_stream_text() {
        let mut short_cells = cached(2, 4, "Ω😀");
        short_cells.extend(numeric(4, 6));
        let short = workbook_bytes(&short_cells);
        assert!(short.len() < 4096);

        let expected = "X".repeat(9000);
        let mut first = vec![0];
        first.extend_from_slice(&expected.as_bytes()[..8221]);
        let mut rest = vec![0];
        rest.extend_from_slice(&expected.as_bytes()[8221..]);
        let mut long_cells = continued_cached(2, 4, 9000, &[&first, &rest]);
        long_cells.extend(numeric(4, 6));
        let long = workbook_bytes(&long_cells);
        assert!(long.len() >= 4096);

        let fixtures = [(short, "Ω😀"), (long, expected.as_str())];
        for version in [cfb::Version::V3, cfb::Version::V4] {
            for name in ["/Workbook", "/Book"] {
                for (contents, expected) in &fixtures {
                    let input = compound_workbook(version, name, contents, contents.len() as u64);
                    let mut cancel = || false;
                    let doc = crate::preview(&input, "compound.xls", &mut cancel).unwrap();
                    assert!(!doc.truncated);
                    assert_eq!(doc.sections.len(), 1);
                    let blocks = &doc.sections[0].blocks;
                    assert_eq!(blocks.len(), 2);
                    assert_eq!((blocks[0].row, blocks[0].column, blocks[0].text.as_str()), (2, 4, *expected));
                    assert_eq!((blocks[1].row, blocks[1].column, blocks[1].text.as_str()), (4, 6, "7"));
                }
            }
        }
    }
    #[test]
    fn compound_workbook_stream_limit_keeps_the_eight_mib_boundary() {
        let contents = workbook_bytes(&numeric(0, 0));
        let maximum = 8 * 1024 * 1024;
        for stream_len in [maximum, maximum + 1] {
            let input = compound_workbook(cfb::Version::V3, "/Workbook", &contents, stream_len);
            assert!(input.len() < crate::INPUT);
            let mut cancel = || false;
            let result = crate::preview(&input, "bounded.xls", &mut cancel);
            if stream_len == maximum {
                let doc = result.unwrap();
                assert!(!doc.truncated);
                assert_eq!(doc.sections.len(), 1);
                assert_eq!(doc.sections[0].blocks.len(), 1);
                assert_eq!(doc.sections[0].blocks[0].text.as_str(), "7");
            } else {
                let error = result.unwrap_err();
                assert_eq!(error.code, "LIMIT");
                assert_eq!(error.message, "Legacy document stream exceeds 8 MiB");
            }
        }
    }
    #[test]
    fn compound_workbook_cancellation_after_admission_stays_cancelled() {
        let contents = workbook_bytes(&cached(2, 4, "Ω😀"));
        let input = compound_workbook(cfb::Version::V3, "/Workbook", &contents, contents.len() as u64);
        let mut admitted = false;
        // Admit the input, then cancel at the next cooperative check. This
        // asserts classification, not how many CFB reads occur or their latency.
        let mut cancel = || std::mem::replace(&mut admitted, true);
        assert_eq!(crate::preview(&input, "cancelled.xls", &mut cancel).unwrap_err().code, "CANCELLED");
    }
    #[test]
    fn apache_poi_word97_fixture_preserves_known_text() {
        // Unmodified Apache POI fixture; provenance and license: scripts/fixtures/README.md.
        let input = include_bytes!("../../../scripts/fixtures/simple.doc");
        let mut cancel = || false;
        let doc = crate::preview(input, "simple.doc", &mut cancel)
            .expect("parse the independent Apache POI Word 97 fixture");
        assert_eq!(doc.format, "DOC");
        assert!(!doc.truncated, "the independent Word 97 fixture must be complete");
        assert!(doc.sections.iter().flat_map(|section| section.blocks.iter())
            .any(|block| block.text.contains("This is a simple file created with Word 97")),
            "preserve the known Word 97 fixture text");
    }

    fn owned_libreoffice_export(name: &str) -> crate::Document {
        use std::{fs, path::{Path, PathBuf}};
        let provided = std::env::var_os("ALLDOC_LEGACY_FIXTURES")
            .expect("set ALLDOC_LEGACY_FIXTURES to the owned LibreOffice export directory");
        let fixtures = PathBuf::from(provided).canonicalize()
            .expect("ALLDOC_LEGACY_FIXTURES must name an existing directory");
        let expected = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../.tmp/native/documents/fixtures/libreoffice")
            .canonicalize().expect("generate the owned LibreOffice exports first");
        assert_eq!(fixtures, expected, "use the owned LibreOffice export directory");
        let bytes = fs::read(fixtures.join(name))
            .unwrap_or_else(|error| panic!("missing or unreadable owned fixture {name}: {error}"));
        let mut cancel = || false;
        let doc = crate::preview(&bytes, name, &mut cancel)
            .unwrap_or_else(|error| panic!("failed to parse owned fixture {name}: {error:?}"));
        assert!(!doc.truncated, "owned fixture {name} must be complete");
        doc
    }

    #[test]
    #[ignore = "requires owned LibreOffice DOC export"]
    fn owned_libreoffice_doc_preserves_unicode_paragraphs() {
        let word = owned_libreoffice_export("sample.doc");
        assert_eq!(word.format, "DOC");
        assert_eq!(word.sections.len(), 1);
        let paragraphs: Vec<&str> = word.sections[0].blocks.iter()
            .map(|block| block.text.as_str()).filter(|text| !text.is_empty()).collect();
        assert_eq!(paragraphs, ["Native heading", "Hello Ω 日本 😀", "Second paragraph"]);
    }

    #[test]
    #[ignore = "requires owned LibreOffice XLS export"]
    fn owned_libreoffice_xls_preserves_unicode_cells_and_coordinates() {
        let workbook = owned_libreoffice_export("sample.xls");
        assert_eq!(workbook.format, "XLS");
        assert_eq!(workbook.sections.len(), 1);
        assert_eq!(workbook.sections[0].title, "Numbers");
        let cells: Vec<(i32, i32, &str)> = workbook.sections[0].blocks.iter()
            .map(|block| (block.row, block.column, block.text.as_str())).collect();
        // LibreOffice exported RK numeric 1 with General formatting, not a boolean.
        // This retained fixture does not qualify boolean fidelity.
        assert_eq!(cells, [(0, 0, "Cell Ω 日本 😀"), (0, 1, "42"), (1, 0, "1")]);
    }

    #[test]
    #[ignore = "requires owned LibreOffice styled XLS export"]
    fn owned_libreoffice_styled_xls_preserves_boolean_cells() {
        let workbook = owned_libreoffice_export("styled.xls");
        assert_eq!(workbook.format, "XLS");
        assert_eq!(workbook.sections.len(), 1);
        assert_eq!(workbook.sections[0].title, "Numbers");
        let cells: Vec<(i32, i32, &str)> = workbook.sections[0].blocks.iter()
            .map(|block| (block.row, block.column, block.text.as_str())).collect();
        assert_eq!(cells, [(0, 0, "Cell Ω 日本 😀"), (0, 1, "42"), (1, 0, "TRUE")]);
    }

    #[test]
    #[ignore = "requires owned LibreOffice PPT export"]
    fn owned_libreoffice_ppt_preserves_unicode_text_and_slide_order() {
        let slides = owned_libreoffice_export("sample.ppt");
        assert_eq!(slides.format, "PPT");
        assert_eq!(slides.sections.len(), 2);
        for (section, expected) in slides.sections.iter()
            .zip(["First slide Ω 日本 😀", "Second slide"]) {
            assert_eq!(section.kind, "slide");
            let paragraphs: Vec<&str> = section.blocks.iter()
                .map(|block| block.text.as_str()).filter(|text| !text.is_empty()).collect();
            assert_eq!(paragraphs, [expected]);
        }
    }

    #[test]
    fn cached_strings_keep_unicode_and_coordinates() {
        let mut cells = numeric(0, 0);
        cells.extend(cached(1, 2, "Ω😀"));
        let d = parse_cells(&cells).unwrap();
        let blocks = &d.sections[0].blocks;
        assert_eq!(blocks.len(), 2);
        assert_eq!(
            (blocks[1].row, blocks[1].column, blocks[1].text.as_str()),
            (1, 2, "Ω😀")
        );
    }
    // A saved string result may span physical BIFF records. Formula tokens
    // remain unevaluated; the cached result is the reader's source of truth.
    fn continued_cached(row: u16, col: u16, units: u16, chunks: &[&[u8]]) -> Vec<u8> {
        let cached = cached(row, col, "X");
        let formula_end = 4 + u16le(&cached, 2).unwrap() as usize;
        let mut out = cached[..formula_end].to_vec();
        let mut first = Vec::from(units.to_le_bytes());
        first.extend_from_slice(chunks[0]);
        out.extend(record(0x0207, &first));
        for chunk in &chunks[1..] {
            out.extend(record(0x003c, chunk));
        }
        out
    }
    #[test]
    fn continued_cached_strings_keep_long_values_and_following_cells() {
        let expected = "X".repeat(9000);
        let mut first = vec![0];
        first.extend_from_slice(&expected.as_bytes()[..8221]);
        let mut rest = vec![0];
        rest.extend_from_slice(&expected.as_bytes()[8221..]);
        let mut cells = continued_cached(2, 4, 9000, &[&first, &rest]);
        cells.extend(numeric(4, 6));
        let doc = parse_cells(&cells).unwrap();
        assert!(!doc.truncated);
        let blocks = &doc.sections[0].blocks;
        assert_eq!(blocks.len(), 2);
        assert_eq!((blocks[0].row, blocks[0].column, blocks[0].text.as_str()), (2, 4, expected.as_str()));
        assert_eq!((blocks[1].row, blocks[1].column, blocks[1].text.as_str()), (4, 6, "7"));
    }
    #[test]
    fn continued_cached_strings_keep_encoding_changes_and_surrogate_pairs() {
        let cells = continued_cached(1, 2, 5, &[
            &[0, b'A'],
            &[1, 0xa9, 0x03, 0x3d, 0xd8],
            &[1, 0x00, 0xde, b'Z', 0],
        ]);
        let doc = parse_cells(&cells).unwrap();
        assert!(!doc.truncated);
        assert_eq!(doc.sections[0].blocks.len(), 1);
        let block = &doc.sections[0].blocks[0];
        assert_eq!((block.row, block.column, block.text.as_str()), (1, 2, "AΩ😀Z"));
    }

    #[test]
    fn cached_strings_share_duplicate_checks() {
        let pairs = [
            (cached(0, 0, "X"), cached(0, 0, "Y")),
            (numeric(0, 0), cached(0, 0, "X")),
            (cached(0, 0, "X"), numeric(0, 0)),
        ];
        for (mut a, b) in pairs {
            a.extend(b);
            assert_eq!(parse_cells(&a).unwrap_err().code, "MALFORMED");
        }
    }
    #[test]
    fn cached_strings_share_record_limit() {
        let mut cells = Vec::new();
        for row in 0..8192 {
            cells.extend(cached(row, 0, "X"));
        }
        let d = parse_cells(&cells).unwrap();
        assert!(d.truncated);
        assert_eq!(d.sections[0].blocks.len(), 4096);
        cells.extend(cached(8192, 0, "X"));
        assert_eq!(parse_cells(&cells).unwrap_err().code, "LIMIT");
        cells.truncate(cells.len() - cached(8192, 0, "X").len());
        cells.extend(numeric(8192, 0));
        assert_eq!(parse_cells(&cells).unwrap_err().code, "LIMIT");
    }
}
