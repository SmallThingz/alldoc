//! Explicit optional Word reader commands. Admission belongs to the qualified caller.
//! Ordinary render/print/text/select commands do not enter this module.
use super::{Region, WordDisplayPage, WordReaderPalette};
use std::ffi::{OsStr, OsString};
use std::io::Read;
use std::path::PathBuf;
use wordcraft_doc::Rgb;

const FULL: &str = "--word-reader-v1";
const DETAIL: &str = "--word-reader-region-v1";

#[derive(Clone, Copy)]
enum Target { Full(u32), Detail(Region) }

struct Request {
    pptx: bool,
    input: PathBuf,
    output: PathBuf,
    page: u32,
    palette: WordReaderPalette,
    target: Target,
}

fn unsigned(value: &OsStr, name: &str) -> Result<u32, String> {
    let value = value.to_str().ok_or_else(|| format!("Invalid {name}"))?;
    if value.is_empty() || !value.bytes().all(|b| b.is_ascii_digit()) {
        return Err(format!("Invalid {name}"));
    }
    value.parse().map_err(|_| format!("Invalid {name}"))
}

fn coordinate(value: &OsStr) -> Result<f64, String> {
    value.to_str().ok_or("Invalid reader coordinate")?.parse()
        .map_err(|_| "Invalid reader coordinate".into())
}

fn color(value: &OsStr) -> Result<Rgb, String> {
    let value = value.to_str().ok_or("Invalid reader color")?;
    if value.len() != 8 || !value.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("Reader color requires eight hexadecimal digits".into());
    }
    let argb = u32::from_str_radix(value, 16).map_err(|_| "Invalid reader color")?;
    if argb >> 24 != 255 { return Err("Reader colors must be opaque".into()); }
    Ok(Rgb((argb >> 16) as u8, (argb >> 8) as u8, argb as u8))
}

// Pure parser: no path canonicalization, files, font configuration or rendering.
fn parse(args: &[OsString]) -> Result<Request, String> {
    let (pptx, detail) = match args.get(1).map(OsString::as_os_str) {
        Some(operation) if operation == OsStr::new(FULL) => (false, false),
        Some(operation) if operation == OsStr::new(DETAIL) => (false, true),
        Some(operation) if operation == OsStr::new("--pptx-reader-v1") => (true, false),
        Some(operation) if operation == OsStr::new("--pptx-reader-region-v1") => (true, true),
        _ => return Err("Unknown reader command".into()),
    };
    if args.len() != if detail { 13 } else { 8 } {
        return Err("Wrong reader argument count".into());
    }
    if args[2].is_empty() || args[3].is_empty() || args[2] == args[3] {
        return Err("Reader input and new output paths must be nonempty and distinct".into());
    }
    let (page, target, palette_at) = if detail {
        let page = unsigned(&args[4], "reader page")?;
        let region = Region {
            left: coordinate(&args[5])?, top: coordinate(&args[6])?,
            right: coordinate(&args[7])?, bottom: coordinate(&args[8])?,
            width: unsigned(&args[9], "reader width")?,
            height: unsigned(&args[10], "reader height")?,
        }.checked()?;
        (page, Target::Detail(region), 11)
    } else {
        let side = unsigned(&args[4], "reader side")?;
        if !(128..=super::MAX_SIDE).contains(&side) {
            return Err("Reader side must be 128 through 2800".into());
        }
        (unsigned(&args[5], "reader page")?, Target::Full(side), 6)
    };
    if u64::from(page) >= super::MAX_PAGES as u64 { return Err("Reader page exceeds limit".into()); }
    Ok(Request {
        pptx,
        input: PathBuf::from(&args[2]), output: PathBuf::from(&args[3]), page, target,
        palette: WordReaderPalette { paper: color(&args[palette_at])?, body: color(&args[palette_at + 1])? },
    })
}

/// Separate dispatch only; no capability probe or ordinary-command reinterpretation.
/// A caller must reject all nonzero exits and partial/unbound output before publication.
pub fn run() -> i32 {
    let args: Vec<_> = std::env::args_os().collect();
    let request = match parse(&args) {
        Ok(request) => request,
        Err(error) => { eprintln!("{error}"); return 2; }
    };
    let region = match request.target { Target::Full(_) => None, Target::Detail(region) => Some(region) };
    let result: Result<WordDisplayPage, String> = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        // Preserve font admission errors in the diagnostic reader receipt before input/layout work.
        // The shared font configuration and success-only report contract remain unchanged.
        super::fonts::configure_worker()?;
        let file = std::fs::File::open(&request.input).map_err(|_| "Visual input unavailable".to_string())?;
        let mut bytes = Vec::new();
        file.take(super::INPUT_LIMIT as u64 + 1).read_to_end(&mut bytes)
            .map_err(|_| "Visual input read failed".to_string())?;
        // The core retains its cancellation/deadline checks. External cancellation remains
        // the existing caller-owned worker lifecycle; no new CLI cancellation channel.
        if request.pptx {
            let mut applied = false;
            let side = match request.target { Target::Full(side) => side, Target::Detail(_) => 0 };
            let page = super::render_target(&bytes, 2, request.page, side, region, None,
                Some((request.palette, &mut applied)), || false)?;
            return Ok(WordDisplayPage { page, palette: request.palette, semantic_applied: applied });
        }
        match request.target {
            Target::Full(side) => super::render_word_display(&bytes, request.page, side, request.palette, || false),
            Target::Detail(region) => super::render_word_region_display(&bytes, request.page, region, request.palette, || false),
        }
    })).unwrap_or_else(|_| Err("Visual engine rejected an invalid document".into()));
    let receipt = if request.pptx {
        super::reader_wire::write_pptx_display_file(&request.output, result, request.palette, region)
    } else {
        super::write_word_display_file(&request.output, result, request.palette, region)
    };
    match receipt {
        Err(_) => 3,
        Ok(false) => 1,
        Ok(true) if super::fonts::write_report().is_err() => 3,
        Ok(true) => 0,
    }
}

/// Fixed page-zero layout admission for an app-packaged worker.
pub fn run_bootstrap() -> i32 {
    let args: Vec<_> = std::env::args_os().collect();
    if !valid_bootstrap_args(&args) { return 2; }
    let result = std::panic::catch_unwind(|| {
        super::fonts::configure_worker()?;
        let file = std::fs::File::open(std::path::Path::new(&args[2])).map_err(|_| "Visual input unavailable".to_owned())?;
        let mut bytes = Vec::new();
        file.take(super::INPUT_LIMIT as u64 + 1).read_to_end(&mut bytes)
            .map_err(|_| "Visual input read failed".to_owned())?;
        super::word_bootstrap(&bytes, || false)
    }).unwrap_or_else(|_| Err("Visual engine rejected an invalid document".into()));
    match super::reader_wire::write_word_bootstrap_file(std::path::Path::new(&args[3]), result) {
        Err(_) => 3,
        Ok(false) => 1,
        Ok(true) if super::fonts::write_report().is_err() => 3,
        Ok(true) => 0,
    }
}

fn valid_bootstrap_args(args: &[OsString]) -> bool {
    args.len() == 4 && args[1] == OsStr::new("--word-bootstrap-v1") &&
        !args[2].is_empty() && !args[3].is_empty() && args[2] != args[3]
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(values: &[&str]) -> Vec<OsString> { values.iter().map(|value| OsString::from(*value)).collect() }
    fn full() -> Vec<OsString> {
        args(&["allrender", FULL, "input with spaces.docx", "new receipt", "1584", "3", "ff091018", "FFEEE6DB"])
    }
    fn detail() -> Vec<OsString> {
        args(&["allrender", DETAIL, "input.docx", "new-receipt", "3", "0.125", "0.25", "0.875", "0.75", "256", "192", "ff091018", "ffeee6db"])
    }

    #[test]
    fn bootstrap_is_a_separate_fixed_page_zero_command() {
        let valid = args(&["allrender", "--word-bootstrap-v1", "source.docx", "receipt"]);
        assert!(valid_bootstrap_args(&valid));
        assert!(!valid_bootstrap_args(&valid[..3]));
        assert!(!valid_bootstrap_args(&full()));
        assert!(!valid_bootstrap_args(&args(&["allrender", "--word-bootstrap-v1", "same", "same"])));
        let mut extra = valid;
        extra.push("0".into());
        assert!(!valid_bootstrap_args(&extra));
    }

    #[test]
    fn full_grammar_keeps_side_before_page_and_opaque_colors() {
        let request = parse(&full()).unwrap();
        assert_eq!(request.input, PathBuf::from("input with spaces.docx"));
        assert_eq!(request.output, PathBuf::from("new receipt"));
        assert_eq!(request.page, 3);
        assert!(matches!(request.target, Target::Full(1584)));
        assert_eq!(request.palette.paper, Rgb(9, 16, 24));
        assert_eq!(request.palette.body, Rgb(238, 230, 219));
    }

    #[test]
    fn detail_grammar_retains_fractional_coordinates_and_output_dimensions() {
        let request = parse(&detail()).unwrap();
        let Target::Detail(region) = request.target else { panic!("Expected detail target") };
        assert_eq!(request.page, 3);
        assert_eq!([region.left, region.top, region.right, region.bottom], [0.125, 0.25, 0.875, 0.75]);
        assert_eq!((region.width, region.height), (256, 192));
    }

    #[test]
    fn pptx_commands_bind_the_same_positional_geometry() {
        for (mut args, command, detail) in [(full(), "--pptx-reader-v1", false),
            (detail(), "--pptx-reader-region-v1", true)] {
            args[1] = command.into();
            let request = parse(&args).unwrap();
            assert!(request.pptx);
            assert_eq!(request.page, 3);
            assert_eq!(matches!(request.target, Target::Detail(_)), detail);
        }
    }

    #[test]
    fn exact_arity_and_commands_preclude_legacy_or_combined_modes() {
        for valid in [full(), detail()] {
            for index in 0..valid.len() {
                let mut missing = valid.clone(); missing.remove(index);
                assert!(parse(&missing).is_err(), "Missing argument {index}");
            }
            for extra in ["--print", "--text", "--select", "--region", "0"] {
                let mut expanded = valid.clone(); expanded.push(extra.into());
                assert!(parse(&expanded).is_err());
            }
            for flag in ["--print", "--text", "--select", "--word-reader-v2", "1"] {
                let mut changed = valid.clone(); changed[1] = flag.into();
                assert!(parse(&changed).is_err());
            }
        }
        assert!(parse(&[]).is_err());
    }

    #[test]
    fn numeric_syntax_and_core_region_admission_reject_invalid_requests() {
        for (at, value) in [(4, "127"), (4, "2801"), (4, "+1584"), (4, " 1584"),
            (5, "-1"), (5, "4294967296"), (5, "1.0")] {
            let mut changed = full(); changed[at] = value.into(); assert!(parse(&changed).is_err());
        }
        let mut page_limit = full(); page_limit[5] = super::super::MAX_PAGES.to_string().into();
        assert!(parse(&page_limit).is_err());
        for (at, value) in [(5, "NaN"), (5, "-0.1"), (5, "0.9"), (6, "inf"),
            (7, "1e999"), (7, "1.1"), (8, "0.25"), (9, "0"), (9, "4097"), (10, "-1")] {
            let mut changed = detail(); changed[at] = value.into(); assert!(parse(&changed).is_err());
        }
        let mut pixels = detail(); pixels[9] = "4000".into(); pixels[10] = "2000".into();
        assert!(parse(&pixels).is_ok());
        pixels[9] = "4001".into(); assert!(parse(&pixels).is_err());
    }

    #[test]
    fn colors_and_path_identity_are_checked_without_file_actions() {
        for at in [6, 7] {
            for value in ["ff0000", "0xff000000", "7f000000", "fg000000", " ff000000", ""] {
                let mut changed = full(); changed[at] = value.into(); assert!(parse(&changed).is_err());
            }
        }
        for at in [2, 3] {
            let mut changed = full(); changed[at] = OsString::new(); assert!(parse(&changed).is_err());
        }
        let mut same = full(); same[3] = same[2].clone(); assert!(parse(&same).is_err());
        // Paths are positional data, even when their bytes resemble an unrelated option.
        let mut named = full(); named[2] = "--print".into();
        assert_eq!(parse(&named).unwrap().input, PathBuf::from("--print"));
    }

    #[cfg(unix)]
    #[test]
    fn raw_non_utf8_paths_survive_parsing_without_lossy_conversion() {
        use std::os::unix::ffi::OsStringExt;
        let mut values = full();
        values[2] = OsString::from_vec(b"input-\xff.docx".to_vec());
        values[3] = OsString::from_vec(b"receipt-\xfe".to_vec());
        let request = parse(&values).unwrap();
        assert_eq!(request.input.into_os_string(), values[2]);
        assert_eq!(request.output.into_os_string(), values[3]);
    }
}
