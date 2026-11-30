use std::io::Read;

mod mermaid_cli {
    // Reuse the qualified consumer bytes; its dependency now binds the maintained export.
    include!(concat!(env!("CARGO_MANIFEST_DIR"), "/../merman-consumer/src/main.rs"));
    pub fn run() { main(); }
}
#[path = "../diagram_managed_dispatch.rs"]
mod managed_dot;
#[path = "../markdown_math.rs"]
mod markdown_math;
#[path = "../mermaid_font_dispatch.rs"]
mod managed_mermaid;

fn main() {
    let operation = std::env::args_os().nth(1);
    if operation.as_deref() == Some(std::ffi::OsStr::new("--pptx-session-v1")) {
        std::process::exit(alldoc_render::pptx_session::run());
    }
    if operation.as_deref() == Some(std::ffi::OsStr::new("--math")) {
        std::process::exit(markdown_math::run());
    }
    if operation.as_deref() == Some(std::ffi::OsStr::new("--mermaid-with-font-plan")) { std::process::exit(managed_mermaid::run()); }
    if operation.as_deref() == Some(std::ffi::OsStr::new("--mermaid")) { mermaid_cli::run(); return; }
    if operation.as_deref() == Some(std::ffi::OsStr::new("--dot")) { std::process::exit(managed_dot::run_managed_dot()); }
    if operation.as_deref() == Some(std::ffi::OsStr::new("--word-bootstrap-v1")) {
        std::process::exit(alldoc_render::word_reader_cli::run_bootstrap());
    }
    if matches!(operation.as_deref().and_then(|s| s.to_str()), Some("--pptx-reader-v1" | "--pptx-reader-region-v1")) {
        std::process::exit(alldoc_render::word_reader_cli::run());
    }
    if operation.as_deref() == Some(std::ffi::OsStr::new("--word-reader-v1"))
        || operation.as_deref() == Some(std::ffi::OsStr::new("--word-reader-region-v1")) {
        std::process::exit(alldoc_render::word_reader_cli::run());
    }
    let a: Vec<String> = std::env::args().collect();
    if a.get(1).is_some_and(|v| v == "--diagram-baseline") {
        if a.len() != 3 { std::process::exit(2); }
        let result = std::panic::catch_unwind(|| alldoc_render::diagram_fonts::export_baseline(std::path::Path::new(&a[2])))
            .unwrap_or_else(|_| Err("Diagram baseline export failed".into()));
        if let Err(error) = result { eprintln!("{error}"); std::process::exit(1); }
        return;
    }
    if a.get(1).is_some_and(|v| v == "--inspect-font") {
        if a.len() != 4 { std::process::exit(2); }
        let result = std::panic::catch_unwind(|| alldoc_render::fonts::inspect_file(std::path::Path::new(&a[2])))
            .unwrap_or_else(|_| Err("Font parser rejected this file".into()));
        let success = result.is_ok();
        let value = result.unwrap_or_else(|error| serde_json::json!({"version":1,"error":error}));
        if std::fs::write(&a[3], serde_json::to_vec(&value).unwrap()).is_err() { std::process::exit(3); }
        std::process::exit(if success { 0 } else { 1 });
    }
    if let Err(error) = alldoc_render::fonts::configure_worker() {
        eprintln!("{error}");
        std::process::exit(1);
    }
    if a.get(1).is_some_and(|v| v == "--sheets") {
        std::process::exit(a.get(2).map_or(2, |path| alldoc_render::sheets::serve(std::path::Path::new(path))));
    }
    let adaptive_text = a.get(1).is_some_and(|v| v == "--pptx-reader-text-v3");
    let adaptive_select = a.get(1).is_some_and(|v| v == "--pptx-reader-select-v3");
    let text_only = adaptive_text || a.get(1).is_some_and(|v| v == "--text");
    let selecting = adaptive_select || a.get(1).is_some_and(|v| v == "--select");
    if text_only || selecting {
        if a.len() != if selecting { 10 } else { 6 } { std::process::exit(2); }
        let kind = a[2].parse().unwrap_or(0);
        if (adaptive_text || adaptive_select) && !valid_pptx_geometry_args(&a) {
            std::process::exit(2);
        }
        let page = a[5].parse().unwrap_or(u32::MAX);
        let points = selecting.then(|| [
            [a[6].parse().unwrap_or(f64::NAN), a[7].parse().unwrap_or(f64::NAN)],
            [a[8].parse().unwrap_or(f64::NAN), a[9].parse().unwrap_or(f64::NAN)],
        ]);
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let file = std::fs::File::open(&a[3]).map_err(|_| "Visual input unavailable".to_string())?;
            let mut bytes = Vec::new();
            file.take(alldoc_render::INPUT_LIMIT as u64 + 1).read_to_end(&mut bytes)
                .map_err(|_| "Visual input read failed".to_string())?;
            if let Some(points) = points {
                let (text, pages) = if adaptive_select {
                    alldoc_render::pptx_reader_selection(&bytes, page, points, || false)?
                } else { alldoc_render::page_selection(&bytes, kind, page, points, || false)? };
                Ok(alldoc_render::selection::context_wire(Ok(text), page, pages))
            } else {
                let (text, pages) = if adaptive_text {
                    alldoc_render::pptx_reader_text(&bytes, page, || false)?
                } else { alldoc_render::page_text(&bytes, kind, page, || false)? };
                Ok(alldoc_render::selection::wire(Ok(text), page, pages))
            }
        })).unwrap_or_else(|_| Err("Visual engine rejected an invalid document".into()));
        let successful = result.is_ok();
        let wire = match result {
            Ok(wire) => wire,
            Err(error) if selecting => alldoc_render::selection::context_wire(Err(error), page, 0),
            Err(error) => alldoc_render::selection::wire(Err(error), page, 0),
        };
        if std::fs::write(&a[4], wire).is_err() { std::process::exit(3); }
        if successful && alldoc_render::fonts::write_report().is_err() { std::process::exit(3); }
        std::process::exit(if successful { 0 } else { 1 });
    }
    let adaptive_region = a.get(1).is_some_and(|v| v == "--pptx-reader-fallback-region-v3");
    if adaptive_region && (a.len() != 12 || !valid_pptx_geometry_args(&a)) {
        std::process::exit(2);
    }
    let regional = adaptive_region || a.get(1).is_some_and(|v| v == "--region");
    if a.len() < if regional { 12 } else { 5 } {
        std::process::exit(2)
    }
    let printing = a.get(1).is_some_and(|v| v == "--print");
    if printing && (a.len() != 9 || a[2] != "1") { std::process::exit(2); }
    let shift = usize::from(regional || printing);
    let kind = a[1 + shift].parse().unwrap_or(0);
    let side = if regional { 0 } else { a[4 + shift].parse().unwrap_or(0) };
    let page = a.get(if printing { 6 } else { 5 }).and_then(|s| s.parse().ok()).unwrap_or(0);
    let region = regional.then(|| alldoc_render::Region {
        left: a[6].parse().unwrap_or(f64::NAN), top: a[7].parse().unwrap_or(f64::NAN),
        right: a[8].parse().unwrap_or(f64::NAN), bottom: a[9].parse().unwrap_or(f64::NAN),
        width: a[10].parse().unwrap_or(0), height: a[11].parse().unwrap_or(0),
    });
    let cancel_after: usize = a.get(if printing { 9 } else if regional { 12 } else { 6 }).and_then(|s| s.parse().ok()).unwrap_or(usize::MAX);
    let mut polls = 0usize;
    let start = std::time::Instant::now();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let file =
            std::fs::File::open(&a[2 + shift]).map_err(|_| "Visual input unavailable".to_string())?;
        let mut bytes = Vec::new();
        file.take(alldoc_render::INPUT_LIMIT as u64 + 1)
            .read_to_end(&mut bytes)
            .map_err(|_| "Visual input read failed".to_string())?;
        let cancel = || {
            polls += 1;
            polls >= cancel_after
        };
        if printing {
            let target = a[7].parse().map_err(|_| "Invalid print width".to_owned())?;
            let (page, text) = alldoc_render::render_word_print(&bytes, page, side, target, cancel)?;
            if let Some(text) = text {
                use std::io::Write;
                std::fs::OpenOptions::new().write(true).create_new(true).open(&a[8])
                    .and_then(|mut file| file.write_all(&text)).map_err(|_| "Cannot write print text receipt".to_owned())?;
            }
            Ok(page)
        }
        else if let Some(region) = region {
            if adaptive_region { alldoc_render::pptx_fallback_region(&bytes, page, region, cancel) }
            else { alldoc_render::render_region(&bytes, kind, page, region, cancel) }
        }
        else { alldoc_render::render(&bytes, kind, page, side, cancel) }
    }))
    .unwrap_or_else(|_| Err("Visual engine rejected an invalid document".into()));
    let successful = result.is_ok();
    let receipt = std::path::Path::new(&a[3 + shift]);
    if alldoc_render::write_wire_file(receipt, result, region).is_err() {
        std::process::exit(3)
    }
    if successful && alldoc_render::fonts::write_report().is_err() { std::process::exit(3); }
    println!(
        "render_ms={} polls={} success={}",
        start.elapsed().as_millis(),
        polls,
        successful
    );
    if !successful {
        std::process::exit(1)
    }
}

// Called only after the command-specific arity check.
fn valid_pptx_geometry_args(args: &[String]) -> bool {
    args[2] == "2" && !args[3].is_empty() && !args[4].is_empty() && args[3] != args[4]
        && args[5].parse::<u32>().is_ok()
}
