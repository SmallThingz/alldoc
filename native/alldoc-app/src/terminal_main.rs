#[cfg(all(target_os = "linux", panic = "abort"))]
compile_error!("alldoc-terminal requires panic unwinding; use --profile terminal-release for optimized builds.");

#[cfg(target_os = "linux")]
fn main() -> Result<(), Box<dyn std::error::Error>> {
    use alldoc_app::terminal_app::{TerminalApp, run_app_with_editor};
    let mut args = std::env::args_os().skip(1);
    let mut paths = Vec::new();
    while let Some(flag) = args.next() {
        if flag == "--help" && paths.is_empty() && args.next().is_none() {
            println!("Usage: alldoc-terminal [--open FILE]...\nPreview up to four explicit local prose documents as text, not original layout.\nDecode before startup; after Back, Open a document advances the batch.\nInitial failure exits; later errors offer Back to the previous document.\nUse app-controlled regular files, not provider URIs or concurrently replaced paths.");
            return Ok(());
        }
        if flag != "--open" { return Err("Usage: alldoc-terminal [--open FILE]...".into()); }
        paths.push(args.next().ok_or("--open requires one local file")?.into());
        if paths.len() > 4 { return Err("At most four local documents per session".into()); }
    }
    let app = if paths.is_empty() { TerminalApp::default() } else { TerminalApp::open_locals(paths)? };
    run_app_with_editor(app, native_ui::terminal::TerminalLineEditor::new())?;
    Ok(())
}

#[cfg(not(target_os = "linux"))]
fn main() -> std::process::ExitCode {
    eprintln!("This terminal launcher currently supports Linux only.");
    std::process::ExitCode::FAILURE
}
