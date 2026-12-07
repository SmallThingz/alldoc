//! Optional Linux native Qt Widgets launcher; no terminal input policy or Android authority.
#[cfg(target_os = "linux")]
fn main() -> std::process::ExitCode {
    use alldoc_app::desktop_app::{self, DesktopApp};
    let mut args = std::env::args_os().skip(1);
    let mut paths = Vec::new();
    while let Some(flag) = args.next() {
        if flag == "--help" && paths.is_empty() && args.next().is_none() {
            println!("Usage: alldoc-desktop [--open FILE]...\nOpen up to four explicit local prose documents from the Library with Tab/Space.\nEach entry retains its Reader cursor across Back; later errors return to the previous local Reader.");
            return std::process::ExitCode::SUCCESS;
        }
        if flag != "--open" {
            eprintln!("Usage: alldoc-desktop [--open FILE]...");
            return std::process::ExitCode::FAILURE;
        }
        let Some(path) = args.next() else {
            eprintln!("--open requires one local file");
            return std::process::ExitCode::FAILURE;
        };
        paths.push(path.into());
        if paths.len() > 4 {
            eprintln!("At most four local documents per session");
            return std::process::ExitCode::FAILURE;
        }
    }
    let app = if paths.is_empty() { Ok(DesktopApp::default()) } else { DesktopApp::open_locals(paths) };
    let result = app.map_err(|error| format!("Unable to open document: {error:?}"))
        .and_then(|app| desktop_app::run(app).map_err(|error| error.to_string()));
    match result {
        Ok(()) => std::process::ExitCode::SUCCESS,
        Err(error) => { eprintln!("{error}"); std::process::ExitCode::FAILURE }
    }
}
#[cfg(not(target_os = "linux"))]
fn main() { eprintln!("The desktop-qt launcher currently requires Linux."); std::process::exit(1); }
