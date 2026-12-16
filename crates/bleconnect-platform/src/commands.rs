//! Local PC shell command executor and OS-specific default command presets.

use std::time::Duration;

use async_trait::async_trait;
use bleconnect_core::ports::{CommandExecutionResult, CommandExecutorPort, RemoteCommand};

const COMMAND_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_OUTPUT_CHARS: usize = 240;

/// Returns 4 sensible OS-appropriate default commands (Lock, Suspend, Reboot, Shutdown).
pub fn default_commands() -> Vec<RemoteCommand> {
    #[cfg(target_os = "windows")]
    {
        vec![
            RemoteCommand {
                id: "lock".into(),
                name: "Lock screen".into(),
                command: "rundll32.exe user32.dll,LockWorkStation".into(),
            },
            RemoteCommand {
                id: "suspend".into(),
                name: "Suspend PC".into(),
                command: "rundll32.exe powrprof.dll,SetSuspendState 0,1,0".into(),
            },
            RemoteCommand {
                id: "reboot".into(),
                name: "Reboot PC".into(),
                command: "shutdown /r /t 0".into(),
            },
            RemoteCommand {
                id: "shutdown".into(),
                name: "Shutdown PC".into(),
                command: "shutdown /s /t 0".into(),
            },
        ]
    }
    #[cfg(not(target_os = "windows"))]
    {
        vec![
            RemoteCommand {
                id: "lock".into(),
                name: "Lock screen".into(),
                command: "loginctl lock-session".into(),
            },
            RemoteCommand {
                id: "suspend".into(),
                name: "Suspend PC".into(),
                command: "systemctl suspend".into(),
            },
            RemoteCommand {
                id: "reboot".into(),
                name: "Reboot PC".into(),
                command: "systemctl reboot".into(),
            },
            RemoteCommand {
                id: "shutdown".into(),
                name: "Shutdown PC".into(),
                command: "systemctl poweroff".into(),
            },
        ]
    }
}

pub struct ShellCommandExecutor;

#[async_trait]
impl CommandExecutorPort for ShellCommandExecutor {
    async fn execute(&self, command: &str) -> CommandExecutionResult {
        let mut proc = {
            #[cfg(target_os = "windows")]
            {
                use std::os::windows::process::CommandExt;
                const CREATE_NO_WINDOW: u32 = 0x0800_0000;
                let mut c = tokio::process::Command::new("cmd");
                c.args(["/C", command]).creation_flags(CREATE_NO_WINDOW);
                c
            }
            #[cfg(not(target_os = "windows"))]
            {
                let mut c = tokio::process::Command::new("sh");
                c.args(["-c", command]);
                c
            }
        };
        proc.kill_on_drop(true);

        match tokio::time::timeout(COMMAND_TIMEOUT, proc.output()).await {
            Ok(Ok(output)) => {
                let ok = output.status.success();
                let exit_code = output.status.code();
                let raw = if ok {
                    String::from_utf8_lossy(&output.stdout).trim().to_string()
                } else {
                    let err = String::from_utf8_lossy(&output.stderr).trim().to_string();
                    if err.is_empty() {
                        String::from_utf8_lossy(&output.stdout).trim().to_string()
                    } else {
                        err
                    }
                };
                let message: String = raw.chars().take(MAX_OUTPUT_CHARS).collect();
                CommandExecutionResult {
                    ok,
                    exit_code,
                    message,
                }
            }
            Ok(Err(err)) => CommandExecutionResult {
                ok: false,
                exit_code: None,
                message: format!("failed to spawn shell: {err}"),
            },
            Err(_) => CommandExecutionResult {
                ok: false,
                exit_code: None,
                message: "command timed out after 15s".into(),
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn shell_executor_runs_echo_and_captures_exit_code() {
        let exec = ShellCommandExecutor;
        let res = exec.execute("echo bleconnect-ok").await;
        assert!(res.ok);
        assert_eq!(res.exit_code, Some(0));
        assert!(res.message.contains("bleconnect-ok"));
    }

    #[tokio::test]
    async fn shell_executor_captures_nonzero_exit_and_stderr() {
        let exec = ShellCommandExecutor;
        #[cfg(target_os = "windows")]
        let cmd = "echo boom 1>&2 & exit /b 42";
        #[cfg(not(target_os = "windows"))]
        let cmd = "echo boom >&2; exit 42";
        let res = exec.execute(cmd).await;
        assert!(!res.ok);
        assert_eq!(res.exit_code, Some(42));
        assert!(res.message.contains("boom"));
    }

    #[test]
    fn default_commands_has_four_unique_presets() {
        let defs = default_commands();
        assert_eq!(defs.len(), 4);
        assert!(defs.iter().any(|c| c.id == "shutdown"));
        assert!(defs.iter().any(|c| c.id == "reboot"));
    }
}
