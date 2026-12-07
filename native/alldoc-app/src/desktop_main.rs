//! Optional Linux native Qt Widgets launcher; no terminal input policy or Android authority.
#[cfg(target_os = "linux")]
fn main() -> std::process::ExitCode {
    use alldoc_app::desktop_app::{self, DesktopApp};
    let mut args = std::env::args_os().skip(1);
    let app = match args.next().as_deref() {
        None => Ok(DesktopApp::default()),
        Some(s) if s == "--help" && args.next().is_none() => {
            println!("Usage: alldoc-desktop [--open FILE]\nOpen the local Library entry with Tab/Space. Reader Back returns to that entry.");
            return std::process::ExitCode::SUCCESS;
        }
        Some(s) if s == "--open" => match (args.next(), args.next()) {
            (Some(path), None) => DesktopApp::open_local(path.into()),
            _ => { eprintln!("Usage: alldoc-desktop [--open FILE]"); return std::process::ExitCode::FAILURE; }
        },
        _ => { eprintln!("Usage: alldoc-desktop [--open FILE]"); return std::process::ExitCode::FAILURE; }
    };
    let result = app.map_err(|error| format!("Unable to open document: {error:?}"))
        .and_then(|app| desktop_app::run(app).map_err(|error| error.to_string()));
    match result {
        Ok(()) => std::process::ExitCode::SUCCESS,
        Err(error) => { eprintln!("{error}"); std::process::ExitCode::FAILURE }
    }
}
#[cfg(not(target_os = "linux"))]
fn main() { eprintln!("The desktop-qt launcher currently requires Linux."); std::process::exit(1); }
