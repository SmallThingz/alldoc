//! Classify the file delivered by an accepted OpenRead receipt on the reader worker.
use std::{
    fs::File,
    io::{self, Read, Seek},
    ops::Range,
    os::unix::fs::FileExt,
};

const PDF_MAGIC: &[u8; 5] = b"%PDF-";

pub(super) enum AcceptedInput {
    Pdf(File),
    Semantic(SemanticInput),
}

#[derive(Debug)]
pub(super) enum ProbeError {
    PdfNeedsCompleteSeekableFile,
    Cancelled,
    Io(io::Error),
}

pub(super) struct SemanticInput {
    file: File,
    prefix: [u8; PDF_MAGIC.len()],
    unread: Range<usize>,
    stream_eof: bool,
}

impl Read for SemanticInput {
    fn read(&mut self, dst: &mut [u8]) -> io::Result<usize> {
        if !self.unread.is_empty() {
            let n = dst.len().min(self.unread.len());
            let end = self.unread.start + n;
            dst[..n].copy_from_slice(&self.prefix[self.unread.start..end]);
            self.unread.start = end;
            return Ok(n);
        }
        if self.stream_eof {
            return Ok(0);
        }
        self.file.read(dst)
    }
}

struct Prefix {
    bytes: [u8; PDF_MAGIC.len()],
    len: usize,
    eof: bool,
}

fn probe(
    mut read: impl FnMut(usize, &mut [u8]) -> io::Result<usize>,
    cancel: &mut dyn FnMut() -> bool,
) -> Result<Prefix, ProbeError> {
    let mut prefix = Prefix { bytes: [0; PDF_MAGIC.len()], len: 0, eof: false };
    loop {
        if cancel() {
            return Err(ProbeError::Cancelled);
        }
        if prefix.eof
            || prefix.len == PDF_MAGIC.len()
            || !PDF_MAGIC.starts_with(&prefix.bytes[..prefix.len])
        {
            return Ok(prefix);
        }
        match read(prefix.len, &mut prefix.bytes[prefix.len..]) {
            Ok(0) => prefix.eof = true,
            Ok(n) => prefix.len += n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(ProbeError::Io(e)),
        }
    }
}

pub(super) fn classify(
    mut file: File,
    cancel: &mut dyn FnMut() -> bool,
) -> Result<AcceptedInput, ProbeError> {
    if cancel() {
        return Err(ProbeError::Cancelled);
    }
    let position = if file.metadata().map_err(ProbeError::Io)?.is_file() {
        loop {
            match file.stream_position() {
                Ok(start) => break Some(start),
                Err(e) if e.kind() == io::ErrorKind::Interrupted => {
                    if cancel() {
                        return Err(ProbeError::Cancelled);
                    }
                }
                Err(_) => break None,
            }
        }
    } else {
        None
    };

    // Probe from the delivered cursor. A nonzero cursor may designate part of a
    // larger file, so even a matching header there cannot admit the file as a PDF.
    let prefix = probe(
        |used, dst| match position {
            Some(start) => file.read_at(dst, start + used as u64),
            None => file.read(dst),
        },
        cancel,
    )?;

    if &prefix.bytes[..prefix.len] == PDF_MAGIC {
        return if position == Some(0) {
            Ok(AcceptedInput::Pdf(file))
        } else {
            Err(ProbeError::PdfNeedsCompleteSeekableFile)
        };
    }

    // Positional reads leave every byte available on the original file. On a
    // stream the consumed bytes must pass through the semantic loader's own limit.
    let replay = position.is_none();
    Ok(AcceptedInput::Semantic(SemanticInput {
        file,
        prefix: prefix.bytes,
        unread: 0..if replay { prefix.len } else { 0 },
        stream_eof: replay && prefix.eof,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        fs::{self, OpenOptions},
        io::{SeekFrom, Write},
        os::fd::{AsRawFd, OwnedFd},
        sync::atomic::{AtomicU64, Ordering},
    };

    fn regular(bytes: &[u8]) -> File {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        loop {
            let seq = NEXT.fetch_add(1, Ordering::Relaxed);
            let name = format!("alldoc-accepted-input-{}-{seq}", std::process::id());
            let path = std::env::temp_dir().join(name);
            let mut writer = match OpenOptions::new().write(true).create_new(true).open(&path) {
                Ok(file) => file,
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(e) => panic!("create fixture: {e}"),
            };
            let file = File::open(&path).unwrap();
            fs::remove_file(path).unwrap();
            writer.write_all(bytes).unwrap();
            return file;
        }
    }

    fn pipe(bytes: &[u8]) -> File {
        let (reader, mut writer) = io::pipe().unwrap();
        writer.write_all(bytes).unwrap();
        File::from(OwnedFd::from(reader))
    }

    fn semantic(file: File) -> SemanticInput {
        match classify(file, &mut || false).unwrap() {
            AcceptedInput::Semantic(reader) => reader,
            AcceptedInput::Pdf(_) => panic!("unexpected PDF"),
        }
    }

    #[test]
    fn partial_magic_at_eof_preserves_all_bytes() {
        for len in 0..PDF_MAGIC.len() {
            let bytes = &PDF_MAGIC[..len];
            for file in [pipe(bytes), regular(bytes)] {
                let mut reader = semantic(file);
                let mut got = Vec::new();
                reader.read_to_end(&mut got).unwrap();
                assert_eq!(got.as_slice(), bytes);
                assert_eq!(reader.read(&mut [0]).unwrap(), 0);
            }
        }
    }

    #[test]
    fn semantic_pipe_replays_consumed_bytes_once_before_the_tail() {
        let bytes = b"%Pdx-not-a-pdf";
        let mut reader = semantic(pipe(bytes));
        assert_eq!(reader.read(&mut []).unwrap(), 0);
        let mut first = [0; 2];
        reader.read_exact(&mut first).unwrap();
        assert_eq!(&first, &bytes[..2]);
        let mut rest = Vec::new();
        reader.read_to_end(&mut rest).unwrap();
        assert_eq!(rest.as_slice(), &bytes[2..]);
        assert!(matches!(classify(pipe(PDF_MAGIC), &mut || false),
            Err(ProbeError::PdfNeedsCompleteSeekableFile)));
    }

    #[test]
    fn pdf_transfers_the_original_file_at_zero() {
        let file = regular(b"%PDF-1.7");
        let fd = file.as_raw_fd();
        let AcceptedInput::Pdf(mut admitted) = classify(file, &mut || false).unwrap() else {
            panic!("regular PDF not classified");
        };
        assert_eq!(admitted.as_raw_fd(), fd);
        assert_eq!(admitted.stream_position().unwrap(), 0);
    }

    #[test]
    fn regular_probe_preserves_delivered_cursor_and_rejects_embedded_pdf() {
        let mut file = regular(b"skip%PD");
        file.seek(SeekFrom::Start(4)).unwrap();
        let fd = file.as_raw_fd();
        let mut reader = semantic(file);
        assert_eq!(reader.file.as_raw_fd(), fd);
        assert_eq!(reader.file.stream_position().unwrap(), 4);
        let mut rest = Vec::new();
        reader.read_to_end(&mut rest).unwrap();
        assert_eq!(rest.as_slice(), b"%PD");

        let mut file = regular(b"skip%PDF-");
        file.seek(SeekFrom::Start(4)).unwrap();
        assert!(matches!(classify(file, &mut || false),
            Err(ProbeError::PdfNeedsCompleteSeekableFile)));
    }

    #[test]
    fn short_reads_and_interruptions_advance_only_on_data() {
        let mut offsets = Vec::new();
        let prefix = probe(|used, dst| {
            offsets.push(used);
            if matches!(offsets.len(), 1 | 3) {
                return Err(io::ErrorKind::Interrupted.into());
            }
            dst[0] = PDF_MAGIC[used];
            Ok(1)
        }, &mut || false).unwrap();
        assert_eq!(offsets, [0, 0, 1, 1, 2, 3, 4]);
        assert_eq!(&prefix.bytes, PDF_MAGIC);
    }

    #[test]
    fn cancellation_and_read_errors_are_distinct_from_eof() {
        use std::cell::Cell;
        let stop = Cell::new(false);
        let cancelled = probe(|_, _| {
            assert!(!stop.replace(true));
            Err(io::ErrorKind::Interrupted.into())
        }, &mut || stop.get());
        assert!(matches!(cancelled, Err(ProbeError::Cancelled)));
        assert!(matches!(classify(pipe(b""), &mut || true), Err(ProbeError::Cancelled)));
        let failed = probe(|_, _| Err(io::ErrorKind::WouldBlock.into()), &mut || false);
        assert!(matches!(failed, Err(ProbeError::Io(e)) if e.kind() == io::ErrorKind::WouldBlock));
    }
}
