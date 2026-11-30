use std::fs::{File, OpenOptions};
use std::io::{Read, Write};
use std::path::Path;

use alldoc_merman_consumer::{Failure, FailureKind, SOURCE_BYTES, render};
use merman::OperationControl;
use serde_json::json;

fn write_new(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let mut file = OpenOptions::new().write(true).create_new(true).open(path)?;
    file.write_all(bytes)
}

fn main() {
    let args: Vec<_> = std::env::args_os().collect();
    if args.len() != 5 || args[1] != "--mermaid" {
        eprintln!("usage: alldoc-merman-consumer --mermaid input.utf8 layout.svg result.json");
        std::process::exit(2);
    }
    let svg_path = Path::new(&args[3]);
    let result_path = Path::new(&args[4]);
    // Each invocation receives fresh private paths from the owning process adapter.
    if svg_path.exists() || result_path.exists() {
        eprintln!("native diagram output already exists");
        std::process::exit(2);
    }
    let outcome = (|| -> Result<_, Failure> {
        let mut source = Vec::new();
        File::open(&args[2]).and_then(|file| file.take((SOURCE_BYTES + 1) as u64).read_to_end(&mut source))
            .map_err(|_| Failure { kind: FailureKind::Renderer, message: "Could not read the owned diagram source.".into() })?;
        if source.len() > SOURCE_BYTES {
            return Err(Failure { kind: FailureKind::Renderer, message: "Diagram source exceeds the 64 KiB reading limit.".into() });
        }
        let source = std::str::from_utf8(&source)
            .map_err(|_| Failure { kind: FailureKind::Renderer, message: "Diagram source is not valid UTF-8.".into() })?;
        render(source, OperationControl::new())
    })();
    let (metadata, exit) = match outcome {
        Ok(layout) => {
            if write_new(svg_path, layout.svg.as_bytes()).is_err() {
                eprintln!("could not write the owned diagram image");
                std::process::exit(2);
            }
            (json!({"ok":true,"width":layout.width,"height":layout.height,"semanticGraph":layout.semantic_graph}), 0)
        }
        Err(error) => {
            let source = error.kind == FailureKind::Source;
            // Bounded display text only; caller cancellation still takes precedence at the join.
            let message: String = error.message.chars().take(2048).collect();
            (json!({"ok":false,"errorKind":if source {"source"} else {"renderer"},"error":message}), if source {1} else {2})
        }
    };
    let encoded = serde_json::to_vec(&metadata).expect("bounded diagram metadata is JSON serializable");
    if write_new(result_path, &encoded).is_err() {
        eprintln!("could not write the owned diagram result");
        std::process::exit(2);
    }
    std::process::exit(exit);
}
