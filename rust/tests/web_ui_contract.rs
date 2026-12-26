use std::{path::PathBuf, process::Command};

#[test]
fn embedded_ui_node_fake_browser_suite_passes() {
    let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let script = manifest.join("tests/web_ui.js");
    let output = Command::new("node")
        .arg("--test")
        .arg(&script)
        .current_dir(&manifest)
        .output()
        .unwrap_or_else(|error| {
            panic!("Node.js is required for the embedded UI behavior suite: {error}")
        });
    assert!(
        output.status.success(),
        "Node embedded UI behavior suite failed with {}\nstdout:\n{}\nstderr:\n{}",
        output.status,
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr),
    );
}
