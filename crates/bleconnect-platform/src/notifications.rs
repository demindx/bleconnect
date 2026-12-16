//! Desktop notification adapters (Linux D-Bus + Windows Toast).
//!
//! Pattern: Adapter
//! Where: crates/bleconnect-platform/src/notifications.rs
//! Why: Translates `bleconnect_core::ports::NotificationPort` calls into
//!      `org.freedesktop.Notifications` D-Bus calls on Linux (with notification
//!      ID tracking for `CloseNotification`) and WinRT Toast notifications on
//!      Windows, keeping `bleconnect-core` free of OS crates.
//! Rejected alternative: Spawning `notify-send` on Linux (cannot reliably
//!      dismiss a notification by ID when dismissed on the phone).

use bleconnect_core::ports::{NotificationPort, PhoneNotification, PortError};

#[cfg(target_os = "linux")]
use std::collections::{HashMap, VecDeque};
#[cfg(target_os = "linux")]
use tokio::sync::Mutex;

/// Formats the desktop notification summary line from Android `app_name` and `title`.
pub fn format_notification_summary(app_name: &str, title: &str) -> String {
    let app = app_name.trim();
    let title = title.trim();
    match (app.is_empty(), title.is_empty()) {
        (true, true) => "Phone notification".to_string(),
        (false, true) => app.to_string(),
        (true, false) => title.to_string(),
        (false, false) => {
            if title.eq_ignore_ascii_case(app) {
                title.to_string()
            } else {
                format!("{app}: {title}")
            }
        }
    }
}

/// Escapes special XML characters and strips XML 1.0 illegal control characters
/// for Windows Toast XML payloads.
pub fn xml_escape(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        if ch.is_control() && !matches!(ch, '\t' | '\n' | '\r') {
            continue;
        }
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            _ => out.push(ch),
        }
    }
    out
}

/// Known Android package -> lowercase desktop process name candidates (without `.exe`).
pub fn desktop_process_candidates(package: &str) -> &'static [&'static str] {
    match package.to_ascii_lowercase().as_str() {
        "org.telegram.messenger"
        | "org.telegram.messenger.web"
        | "org.thunderdog.challegram"
        | "tw.nekomimi.nekogram"
        | "com.radolyn.ayugram"
        | "org.telegram.plus" => &[
            "telegram-desktop",
            "telegram",
            "ayugram-desktop",
            "ayugram",
            "64gram-desktop",
            "kotatogram-desktop",
            "materialgram",
        ],
        "com.discord" => &["discord", "vesktop", "armcord", "webcord", "legcord", "dorion"],
        "com.slack" => &["slack"],
        "com.whatsapp" | "com.whatsapp.w4b" => &["whatsapp", "wasistlos", "zapzap", "whatsapp-for-linux"],
        "org.thoughtcrime.securesms" => &["signal-desktop", "signal"],
        "com.viber.voip" => &["viber"],
        "com.skype.raider" => &["skype", "skypeforlinux"],
        "com.microsoft.teams" => &["teams", "teams-for-linux", "ms-teams"],
        "com.spotify.music" => &["spotify"],
        "com.valvesoftware.android.steam.community" => &["steam"],
        "com.google.android.gm" | "com.fsck.k9" | "net.thunderbird.android" => {
            &["thunderbird", "thunderbird-bin", "betterbird", "betterbird-bin"]
        }
        "im.vector.app" | "io.element.android.x" => &["element-desktop", "element"],
        "us.zoom.videomeetings" => &["zoom", "zoom.real"],
        "com.vkontakte.android" => &["vk-messenger", "vk"],
        "com.mattermost.rn" => &["mattermost-desktop", "mattermost"],
        _ => &[],
    }
}

fn normalize_process_name(name: &str) -> String {
    let lower = name.trim().to_ascii_lowercase();
    lower.strip_suffix(".exe").unwrap_or(&lower).to_string()
}

/// Checks whether any currently running desktop process corresponds to the given
/// Android `package` or `app_name`.
pub fn matches_running_process(package: &str, app_name: &str, running: &[String]) -> bool {
    let normalized_running: Vec<String> = running
        .iter()
        .map(|p| normalize_process_name(p))
        .filter(|p| !p.is_empty())
        .collect();

    let candidates = desktop_process_candidates(package);
    if !candidates.is_empty() {
        return normalized_running.iter().any(|proc_name| {
            candidates.iter().any(|cand| {
                if proc_name == cand || proc_name.starts_with(&format!("{cand}-")) {
                    return true;
                }
                // Linux `/proc/<pid>/comm` is truncated to 15 bytes by the kernel.
                cand.len() > 15 && proc_name == &cand[..15]
            })
        });
    }

    // Fallback: match single-word app_name (>= 4 chars) directly against process names.
    let app = app_name.trim().to_ascii_lowercase();
    if app.len() >= 4 && !app.contains(' ') {
        return normalized_running
            .iter()
            .any(|proc_name| proc_name == &app || proc_name == &format!("{app}-desktop"));
    }
    false
}

#[cfg(target_os = "linux")]
fn running_process_names() -> Vec<String> {
    let mut names = Vec::new();
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return names;
    };
    for entry in entries.flatten() {
        let fname = entry.file_name();
        let Some(s) = fname.to_str() else { continue };
        if !s.bytes().all(|b| b.is_ascii_digit()) {
            continue;
        }
        if let Ok(comm) = std::fs::read_to_string(entry.path().join("comm")) {
            let trimmed = comm.trim();
            if !trimmed.is_empty() {
                names.push(trimmed.to_string());
            }
        }
    }
    names
}

#[cfg(target_os = "windows")]
async fn running_process_names_async() -> Vec<String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;

    let Ok(out) = tokio::process::Command::new("tasklist")
        .args(["/FO", "CSV", "/NH"])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .await
    else {
        return Vec::new();
    };
    if !out.status.success() {
        return Vec::new();
    }
    let text = String::from_utf8_lossy(&out.stdout);
    text.lines()
        .filter_map(|line| line.split(',').next())
        .map(|col| col.trim().trim_matches('"').to_string())
        .filter(|s| !s.is_empty())
        .collect()
}

#[cfg(target_os = "linux")]
struct TrackedNotifications {
    by_id: HashMap<String, u32>,
    order: VecDeque<String>,
}

#[cfg(target_os = "linux")]
impl TrackedNotifications {
    fn new() -> Self {
        Self {
            by_id: HashMap::new(),
            order: VecDeque::new(),
        }
    }

    fn insert(&mut self, id: String, dbus_id: u32) {
        if self.by_id.contains_key(&id) {
            self.by_id.insert(id, dbus_id);
            return;
        }
        while self.by_id.len() >= 200 {
            if let Some(oldest) = self.order.pop_front() {
                self.by_id.remove(&oldest);
            } else {
                break;
            }
        }
        self.order.push_back(id.clone());
        self.by_id.insert(id, dbus_id);
    }

    fn remove(&mut self, id: &str) -> Option<u32> {
        let removed = self.by_id.remove(id);
        if removed.is_some() {
            if let Some(pos) = self.order.iter().position(|k| k == id) {
                self.order.remove(pos);
            }
        }
        removed
    }
}

pub struct DesktopNotificationAdapter {
    #[cfg(target_os = "linux")]
    active_ids: Mutex<TrackedNotifications>,
    #[cfg(target_os = "linux")]
    session_conn: Mutex<Option<zbus::Connection>>,
}

impl DesktopNotificationAdapter {
    pub fn new() -> Self {
        Self {
            #[cfg(target_os = "linux")]
            active_ids: Mutex::new(TrackedNotifications::new()),
            #[cfg(target_os = "linux")]
            session_conn: Mutex::new(None),
        }
    }

    #[cfg(target_os = "linux")]
    async fn dbus_connection(&self) -> Result<zbus::Connection, PortError> {
        let mut guard = self.session_conn.lock().await;
        if let Some(conn) = guard.as_ref() {
            return Ok(conn.clone());
        }
        let conn = zbus::Connection::session()
            .await
            .map_err(|err| PortError::Unavailable(format!("dbus session unavailable: {err}")))?;
        *guard = Some(conn.clone());
        Ok(conn)
    }

    #[cfg(target_os = "linux")]
    async fn reset_dbus_connection(&self) {
        *self.session_conn.lock().await = None;
    }
}

impl Default for DesktopNotificationAdapter {
    fn default() -> Self {
        Self::new()
    }
}

#[async_trait::async_trait]
impl NotificationPort for DesktopNotificationAdapter {
    #[cfg(target_os = "linux")]
    async fn show(&self, notification: &PhoneNotification) -> Result<(), PortError> {
        let summary = format_notification_summary(&notification.app_name, &notification.title);
        let body = notification.text.trim();

        let replaces_id = {
            let map = self.active_ids.lock().await;
            map.by_id.get(&notification.id).copied().unwrap_or(0)
        };

        let conn = self.dbus_connection().await?;

        let actions: Vec<&str> = Vec::new();
        let hints: HashMap<&str, zbus::zvariant::Value<'_>> = HashMap::new();
        let reply = match conn
            .call_method(
                Some("org.freedesktop.Notifications"),
                "/org/freedesktop/Notifications",
                Some("org.freedesktop.Notifications"),
                "Notify",
                &(
                    "BLEConnect",
                    replaces_id,
                    "phone",
                    summary.as_str(),
                    body,
                    actions,
                    hints,
                    -1i32,
                ),
            )
            .await
        {
            Ok(r) => r,
            Err(err) => {
                self.reset_dbus_connection().await;
                return Err(PortError::Unavailable(format!("dbus Notify failed: {err}")));
            }
        };

        let dbus_id: u32 = reply.body().deserialize().map_err(|err| {
            PortError::Unavailable(format!("dbus Notify reply decode failed: {err}"))
        })?;

        if !notification.id.is_empty() && dbus_id > 0 {
            let mut map = self.active_ids.lock().await;
            map.insert(notification.id.clone(), dbus_id);
        }
        Ok(())
    }

    #[cfg(target_os = "linux")]
    async fn dismiss(&self, id: &str) -> Result<(), PortError> {
        let dbus_id = {
            let mut map = self.active_ids.lock().await;
            map.remove(id)
        };
        let Some(dbus_id) = dbus_id else {
            return Ok(());
        };

        let conn = self.dbus_connection().await?;
        if conn
            .call_method(
                Some("org.freedesktop.Notifications"),
                "/org/freedesktop/Notifications",
                Some("org.freedesktop.Notifications"),
                "CloseNotification",
                &(dbus_id,),
            )
            .await
            .is_err()
        {
            self.reset_dbus_connection().await;
        }
        Ok(())
    }

    #[cfg(target_os = "windows")]
    async fn show(&self, notification: &PhoneNotification) -> Result<(), PortError> {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;

        let summary = xml_escape(&format_notification_summary(
            &notification.app_name,
            &notification.title,
        ));
        let body = xml_escape(notification.text.trim());
        let xml = format!(
            "<toast><visual><binding template=\"ToastText02\"><text id=\"1\">{summary}</text><text id=\"2\">{body}</text></binding></visual></toast>"
        );
        let xml_ps = xml.replace('\'', "''");
        let script = format!(
            "[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null; \
             [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] | Out-Null; \
             $doc = New-Object Windows.Data.Xml.Dom.XmlDocument; \
             $doc.LoadXml('{xml_ps}'); \
             $toast = [Windows.UI.Notifications.ToastNotification]::new($doc); \
             [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('BLEConnect').Show($toast)"
        );

        let mut cmd = tokio::process::Command::new("powershell");
        cmd.args([
            "-NoProfile",
            "-NonInteractive",
            "-WindowStyle",
            "Hidden",
            "-Command",
            &script,
        ])
        .creation_flags(CREATE_NO_WINDOW)
        .kill_on_drop(true);

        let status = tokio::time::timeout(std::time::Duration::from_secs(10), cmd.status())
            .await
            .map_err(|_| PortError::Unavailable("Windows Toast timed out".into()))?
            .map_err(|err| PortError::Unavailable(format!("Windows Toast launch failed: {err}")))?;

        if !status.success() {
            return Err(PortError::Unavailable(format!(
                "Windows Toast exited with status {status}"
            )));
        }
        Ok(())
    }

    #[cfg(target_os = "windows")]
    async fn dismiss(&self, _id: &str) -> Result<(), PortError> {
        Ok(())
    }

    async fn is_app_running(&self, package: &str, app_name: &str) -> bool {
        #[cfg(target_os = "linux")]
        let procs = tokio::task::spawn_blocking(running_process_names)
            .await
            .unwrap_or_default();
        #[cfg(target_os = "windows")]
        let procs = running_process_names_async().await;
        matches_running_process(package, app_name, &procs)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_summary_cleanly() {
        assert_eq!(
            format_notification_summary("Telegram", "Alex"),
            "Telegram: Alex"
        );
        assert_eq!(format_notification_summary("Telegram", "telegram"), "telegram");
        assert_eq!(format_notification_summary("WhatsApp", ""), "WhatsApp");
        assert_eq!(format_notification_summary("", "New message"), "New message");
        assert_eq!(format_notification_summary("", ""), "Phone notification");
    }

    #[test]
    fn escapes_xml_special_chars() {
        assert_eq!(
            xml_escape("Tom & Jerry <1> \"hi\" 'ok'"),
            "Tom &amp; Jerry &lt;1&gt; &quot;hi&quot; &apos;ok&apos;"
        );
        assert_eq!(xml_escape("Hello\u{0000}\u{0007}\nWorld"), "Hello\nWorld");
    }

    #[test]
    fn matches_known_and_fallback_running_desktop_apps() {
        let procs = vec![
            "Telegram.exe".to_string(),
            "vesktop".to_string(),
            "obsidian".to_string(),
            "kotatogram-desk".to_string(), // 15-byte Linux /proc/<pid>/comm truncation
        ];
        assert!(matches_running_process(
            "org.telegram.messenger",
            "Telegram",
            &procs
        ));
        assert!(matches_running_process(
            "org.telegram.plus",
            "Kotatogram",
            &["kotatogram-desk".to_string()]
        ));
        assert!(matches_running_process("com.discord", "Discord", &procs));
        assert!(matches_running_process(
            "md.obsidian",
            "Obsidian",
            &procs
        ));
        assert!(!matches_running_process("com.slack", "Slack", &procs));
        assert!(!matches_running_process("com.bank.app", "My Bank", &procs));
    }
}
