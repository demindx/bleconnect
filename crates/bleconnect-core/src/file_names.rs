//! File name sanitization and collision-safe naming (docs/spec.md section 9.6).

use std::path::Path;

pub const MAX_NAME_BYTES: usize = 255;

/// Reduce a peer-supplied file name to one safe path component (spec 9.6).
pub fn sanitize_file_name(name: &str) -> Result<String, String> {
    let normalized = name.replace('\\', "/");
    let base = normalized.rsplit('/').next().unwrap_or("");
    let filtered: String = base.chars().filter(|&c| is_printable(c)).collect();
    let trimmed = filtered.trim().trim_matches('.');
    if trimmed.is_empty() || trimmed.chars().all(|c| c == '.' || c.is_whitespace()) {
        return Err("file name contains only dots and whitespace".to_string());
    }
    Ok(truncate_name(trimmed, MAX_NAME_BYTES))
}

fn is_printable(c: char) -> bool {
    // Matches Python's str.isprintable() closely: reject control characters and
    // non-space Unicode separators/format characters (line/paragraph separators,
    // zero-width/bidi format chars, surrogates, etc.).
    if c == ' ' {
        return true;
    }
    if c.is_control() {
        return false;
    }
    // Reject Unicode line/paragraph separators and other whitespace besides ASCII space
    if c.is_whitespace() {
        return false;
    }
    // Reject common invisible/format characters (Cf category like U+200B..U+200F, U+202A..U+202E, U+FEFF)
    !matches!(
        c as u32,
        0x00AD
            | 0x061C
            | 0x180E
            | 0x200B..=0x200F
            | 0x202A..=0x202E
            | 0x2060..=0x206F
            | 0xFEFF
    )
}

fn truncate_name(name: &str, limit: usize) -> String {
    if name.len() <= limit {
        return name.to_string();
    }
    if let Some((stem, ext)) = name.rsplit_once('.') {
        let ext_chars = ext.chars().count();
        if ext_chars > 0 && ext_chars <= 20 {
            let suffix = format!(".{ext}");
            if suffix.len() < limit {
                let room = limit - suffix.len();
                let truncated_stem = truncate_utf8_bytes(stem, room);
                return format!("{truncated_stem}{suffix}");
            }
        }
    }
    truncate_utf8_bytes(name, limit).to_string()
}

fn truncate_utf8_bytes(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = max_bytes;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// Find a collision-free destination filename in `root` (spec 9.6),
/// reserving room so `<candidate>.part` never exceeds `MAX_NAME_BYTES`.
pub fn unique_file_name(root: &Path, name: &str) -> Result<String, std::io::Error> {
    const PART_SUFFIX_LEN: usize = ".part".len();
    let max_final_bytes = MAX_NAME_BYTES - PART_SUFFIX_LEN;
    let base_name = truncate_name(name, max_final_bytes);

    let available = |candidate: &str| {
        !root.join(candidate).exists() && !root.join(format!("{candidate}.part")).exists()
    };
    if available(&base_name) {
        return Ok(base_name);
    }
    let (stem, suffix) = match base_name.rsplit_once('.') {
        Some((s, ext)) if !ext.is_empty() => (s, format!(".{ext}")),
        _ => (base_name.as_str(), String::new()),
    };
    for index in 1..10_000u32 {
        let tag = format!(" ({index}){suffix}");
        let stem_room = max_final_bytes.saturating_sub(tag.len());
        let trimmed_stem = truncate_utf8_bytes(stem, stem_room);
        let candidate = format!("{trimmed_stem}{tag}");
        if available(&candidate) {
            return Ok(candidate);
        }
    }
    Err(std::io::Error::new(
        std::io::ErrorKind::AlreadyExists,
        "could not find a free destination name",
    ))
}
