use std::process::Command;

#[cfg(windows)]
pub fn python_command() -> Command {
    Command::new("python")
}

#[cfg(not(windows))]
pub fn python_command() -> Command {
    Command::new("python3")
}
