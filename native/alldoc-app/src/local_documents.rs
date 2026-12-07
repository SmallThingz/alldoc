//! One bounded local-file decode worker, shared by the desktop entrypoints.
use crate::document;
use std::{collections::VecDeque, path::PathBuf};

pub(crate) fn load(paths: Vec<PathBuf>) -> Result<VecDeque<Result<document::Document, document::OpenError>>, document::OpenError> {
    if paths.is_empty() || paths.len() > 4 {
        return Err(document::OpenError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidInput, "Expected one to four local documents")));
    }
    let worker = std::thread::Builder::new().name("alldoc-open".into()).spawn(move || {
        let mut documents = VecDeque::with_capacity(paths.len());
        for (index, path) in paths.into_iter().enumerate() {
            let result = document::open(&path, &mut || false).and_then(|doc| {
                if matches!(document::external_text_kind(&doc), Some(document::ExternalTextKind::Document)) {
                    Ok(doc)
                } else {
                    Err(document::OpenError::Io(std::io::Error::new(
                        std::io::ErrorKind::Unsupported, "No prose text preview for this document")))
                }
            });
            if index == 0 { documents.push_back(Ok(result?)); }
            else { documents.push_back(result); }
        }
        Ok(documents)
    }).map_err(document::OpenError::Io)?;
    worker.join().map_err(|_| document::OpenError::Io(
        std::io::Error::other("document worker failed")))?
}
