#[cfg(not(feature = "descriptor-flags"))]
fn main() {}

#[cfg(feature = "descriptor-flags")]
use std::{env, path::PathBuf, process::Command};
#[cfg(feature = "descriptor-flags")]
fn run(command: &mut Command) {
    assert!(command.status().expect("native compiler unavailable").success(),
            "native bridge compile failed");
}
#[cfg(feature = "descriptor-flags")]
fn main() {
    for var in ["ALLDOC_DOC_CC", "ALLDOC_DOC_AR", "ALLDOC_DOC_JNI_INCLUDE"] {
        println!("cargo:rerun-if-env-changed={var}");
    }
    // Cargo sets both. Cross/Android builds must never silently compile host C.
    let target = env::var("TARGET").expect("Cargo TARGET is required");
    let host = env::var("HOST").expect("Cargo HOST is required");
    let cross = target != host || target.contains("android");
    let tool = |key, fallback: &str| env::var_os(key).unwrap_or_else(|| {
        assert!(!cross, "explicit {key} is required for {target}");
        fallback.into()
    });
    let compiler = tool("ALLDOC_DOC_CC", "cc");
    let archiver = tool("ALLDOC_DOC_AR", "ar");
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    let mut objects = Vec::with_capacity(2);
    for source in ["descriptor_flags.c"].into_iter()
        .chain(cfg!(feature = "catalog-jni").then_some("bridge.c")) {
        println!("cargo:rerun-if-changed={source}");
        let object = out.join(source).with_extension("o");
        let mut cc = Command::new(&compiler);
        cc.args(["-std=c11", "-O2", "-fPIC", "-fvisibility=hidden",
                 "-fstack-protector-strong", "-D_FORTIFY_SOURCE=2",
                 "-Wall", "-Wextra", "-Werror", "-c", source, "-o"]).arg(&object);
        if source == "bridge.c" {
            if !cfg!(feature = "legacy-jni") { cc.arg("-DALLDOC_CATALOG_ONLY"); }
            if let Some(include) = env::var_os("ALLDOC_DOC_JNI_INCLUDE") {
                cc.arg("-I").arg(&include).arg("-I").arg(PathBuf::from(include).join("linux"));
            }
        }
        run(&mut cc);
        objects.push(object);
    }
    let archive = out.join("libzfmbridge.a");
    // Do not retain bridge.o if a reused output switches to flags-only.
    if archive.exists() { std::fs::remove_file(&archive).expect("remove old bridge archive"); }
    run(Command::new(archiver).arg("crs").arg(archive).args(objects));
    println!("cargo:rustc-link-search=native={}", out.display());
    println!("cargo:rustc-link-lib=static=zfmbridge");
}
