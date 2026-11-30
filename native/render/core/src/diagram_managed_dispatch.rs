// Staged shared-worker branch. Final linkage must use the selected managed DOT backend,
// its complete archive/rescan contract and --wrap=gv_fopen; this is not a standalone fallback.
#[path="diagram_text_geometry.rs"] pub(crate) mod diagram_text_geometry;
#[path="dot_selection_receipts.rs"] mod dot_selection_receipts;
#[path="dot_census.rs"] mod dot_census;
#[path="dot_selection_svg.rs"] mod dot_selection_svg;
#[path="dot_selection_paint.rs"] mod dot_selection_paint;
#[path="dot_selection_publish.rs"] mod dot_selection_publish;
use alldoc_render::diagram_font_plan::DiagramFontPlan;
use serde_json::{Value, json};
use std::ffi::CString;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::os::raw::{c_char, c_int, c_void};
use std::os::unix::ffi::OsStrExt;
use std::path::Path;

const BASE_METADATA_BYTES: usize = 64 * 1024;
const FONT_USAGE_BYTES: usize = alldoc_render::diagram_font_plan::MAX_USAGE_BYTES;
const COMPLETE_METADATA_BYTES: usize = BASE_METADATA_BYTES + FONT_USAGE_BYTES;

unsafe extern "C" {
    fn alldoc_dot_main_with_font_plan(argc: c_int, argv: *mut *mut c_char,
        plan: *const c_void) -> c_int;
}

/// The common CLI calls this only for --dot; all document and Mermaid argument shapes stay unchanged.
/// The plan is borrowed by C until layout, graph and span cleanup have completed synchronously.
pub fn run_managed_dot() -> i32 {
    let args: Vec<_> = std::env::args_os().collect();
    if args.len() != 5 || args[1] != "--dot" {
        eprintln!("Expected --dot INPUT_UTF8 OUTPUT_SVG OUTPUT_JSON");
        return 2;
    }
    let result_path = Path::new(&args[4]);
    let run = || -> Result<i32, String> {
        alldoc_render::fonts::configure_worker()?;
        let plan = DiagramFontPlan::from_worker_environment()?;
        let argv: Vec<CString> = args.iter().map(|value| CString::new(value.as_bytes())
            .map_err(|_| "A diagram argument contains a NUL byte".to_string())).collect::<Result<_, _>>()?;
        let mut pointers: Vec<*mut c_char> = argv.iter().map(|value| value.as_ptr().cast_mut()).collect();
        pointers.push(std::ptr::null_mut());
        let requested = std::env::var_os("ALLDOC_DIAGRAM_SELECTION").as_deref() == Some(std::ffi::OsStr::new("1"));
        let mut receipts = requested.then(dot_selection_receipts::Receipts::default);
        let exit = match receipts.as_mut() {
            Some(selected) => selected.run(argv.len() as c_int, pointers.as_mut_ptr(), &plan),
            None => unsafe { alldoc_dot_main_with_font_plan(argv.len() as c_int, pointers.as_mut_ptr(),
                (&plan as *const DiagramFontPlan).cast()) },
        };
        if exit != 0 { return Ok(exit); }
        // C returned success only after releasing its graph and exact face loans. Read its owned
        // terminal metadata, add observations from this same plan, then publish before process exit.
        let mut bytes = Vec::new();
        fs::File::open(result_path).map_err(|e| e.to_string())?
            .take((BASE_METADATA_BYTES + 1) as u64).read_to_end(&mut bytes).map_err(|e| e.to_string())?;
        if bytes.is_empty() || bytes.len() > BASE_METADATA_BYTES { return Err("DOT metadata exceeds its reading limit".into()); }
        let mut result: Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
        let object = result.as_object_mut().ok_or("DOT metadata must be an object")?;
        if object.get("ok") != Some(&Value::Bool(true)) || object.contains_key("fontUsage") {
            return Err("DOT metadata disagrees with its successful exit".into());
        }
        let usage = plan.checked_usage()?;
        if serde_json::to_vec(&usage).map_err(|e| e.to_string())?.len() > FONT_USAGE_BYTES {
            return Err("Diagram font observations exceed their reading limit".into());
        }
        object.insert("fontUsage".into(), usage);
        let encoded = match receipts {
            Some(receipts) => dot_selection_publish::encode(Path::new(&args[3]), &receipts, &mut result)
                .map_err(|_| "Diagram selection metadata exceeds its reading limit".to_string())?,
            None => serde_json::to_vec(&result).map_err(|e| e.to_string())?,
        };
        if encoded.len() > COMPLETE_METADATA_BYTES { return Err("Diagram metadata exceeds its reading limit".into()); }
        let staging = result_path.with_extension("font-result.json");
        let mut output = OpenOptions::new().write(true).create_new(true).open(&staging).map_err(|e| e.to_string())?;
        output.write_all(&encoded).map_err(|e| e.to_string())?;
        drop(output);
        fs::rename(staging, result_path).map_err(|e| e.to_string())?;
        Ok(0)
    };
    match run() {
        Ok(exit) => exit,
        Err(error) => {
            eprintln!("{error}");
            // Before C admission the path is fresh. After its successful output, leave that exact
            // owned result intact on error; nonzero exit prevents app publication in either case.
            if let Ok(mut output) = OpenOptions::new().write(true).create_new(true).open(result_path) {
                let bounded: String = error.chars().take(4096).collect();
                let _ = write!(output, "{}", json!({"ok":false,"errorKind":"renderer","error":bounded}));
            }
            2
        }
    }
}
