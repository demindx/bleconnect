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
use std::collections::HashMap;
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

/// Escapes special XML characters for Windows Toast XML payloads.
pub fn xml_escape(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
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

pub struct DesktopNotificationAdapter {
    #[cfg(target_os = "linux")]
    active_ids: Mutex<HashMap<String, u32>>,
}

impl DesktopNotificationAdapter {
    pub fn new() -> Self {
        Self {
            #[cfg(target_os = "linux")]
            active_ids: Mutex::new(HashMap::new()),
        }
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
            map.get(&notification.id).copied().unwrap_or(0)
        };

        let conn = zbus::Connection::session()
            .await
            .map_err(|err| PortError::Unavailable(format!("dbus session unavailable: {err}")))?;

        let actions: Vec<&str> = Vec::new();
        let hints: HashMap<&str, zbus::zvariant::Value<'_>> = HashMap::new();
        let reply = conn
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
            .map_err(|err| PortError::Unavailable(format!("dbus Notify failed: {err}")))?;

        let dbus_id: u32 = reply.body().deserialize().map_err(|err| {
            PortError::Unavailable(format!("dbus Notify reply decode failed: {err}"))
        })?;

        if !notification.id.is_empty() && dbus_id > 0 {
            let mut map = self.active_ids.lock().await;
            if map.len() >= 200 {
                map.clear();
            }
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

        let conn = zbus::Connection::session()
            .await
            .map_err(|err| PortError::Unavailable(format!("dbus session unavailable: {err}")))?;
        let _ = conn
            .call_method(
                Some("org.freedesktop.Notifications"),
                "/org/freedesktop/Notifications",
                Some("org.freedesktop.Notifications"),
                "CloseNotification",
                &(dbus_id,),
            )
            .await;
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

        let status = tokio::process::Command::new("powershell")
            .args([
                "-NoProfile",
                "-NonInteractive",
                "-WindowStyle",
                "Hidden",
                "-Command",
                &script,
            ])
            .creation_flags(CREATE_NO_WINDOW)
            .status()
            .await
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
    }
}
