use std::fs;
use std::path::{Component, Path, PathBuf};

pub fn is_loopback_addr(addr: &str) -> bool {
    let host = if let Some(rest) = addr.strip_prefix('[') {
        rest.split(']').next().unwrap_or("")
    } else {
        addr.split(':').next().unwrap_or("")
    };
    matches!(host, "127.0.0.1" | "localhost" | "::1")
}

pub fn security_headers() -> [(&'static str, &'static str); 4] {
    [
        ("X-Content-Type-Options", "nosniff"),
        ("X-Frame-Options", "DENY"),
        ("Referrer-Policy", "no-referrer"),
        ("Cache-Control", "no-store"),
    ]
}

pub fn mime_type_for(path: &Path) -> &'static str {
    match path.extension().and_then(|s| s.to_str()).unwrap_or("") {
        "html" => "text/html; charset=utf-8",
        "js" | "mjs" => "application/javascript; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "json" => "application/json; charset=utf-8",
        "svg" => "image/svg+xml",
        "png" => "image/png",
        _ => "application/octet-stream",
    }
}

pub fn resolve_bundle_asset(bundle_root: &Path, raw_url_path: &str) -> Option<PathBuf> {
    if raw_url_path.contains('\0') {
        return None;
    }
    let clean_path = raw_url_path.split('?').next().unwrap_or("/");
    let trimmed = clean_path.strip_prefix("/desktop").unwrap_or(clean_path);
    let rel_str = trimmed.trim_start_matches('/');
    let rel = if rel_str.is_empty() {
        Path::new("index.html")
    } else {
        Path::new(rel_str)
    };

    for comp in rel.components() {
        match comp {
            Component::Normal(_) => {}
            _ => return None,
        }
    }

    let canon_root = fs::canonicalize(bundle_root).ok()?;
    let candidate = canon_root.join(rel);
    if !candidate.is_file() {
        return None;
    }
    let canon_file = fs::canonicalize(candidate).ok()?;
    if !canon_file.starts_with(&canon_root) {
        return None;
    }
    Some(canon_file)
}

pub fn build_self_check_json(
    bundle_root: &Path,
    listen: &str,
    api_upstream: &str,
) -> Result<String, String> {
    if !is_loopback_addr(listen) {
        return Err(format!("non-loopback listen address rejected: {listen}"));
    }
    if !is_loopback_addr(api_upstream) {
        return Err(format!("non-loopback upstream address rejected: {api_upstream}"));
    }
    let index = resolve_bundle_asset(bundle_root, "/")
        .ok_or_else(|| format!("missing index.html in bundle dir {}", bundle_root.display()))?;
    Ok(format!(
        "{{\"shell\":\"qantara-desktop\",\"version\":\"1.0.0\",\"loopbackOnly\":true,\"listen\":\"{}\",\"apiUpstream\":\"{}\",\"indexAsset\":\"{}\"}}",
        listen,
        api_upstream,
        index.display()
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[test]
    fn enforces_loopback_only() {
        assert!(is_loopback_addr("127.0.0.1:4190"));
        assert!(is_loopback_addr("localhost:4190"));
        assert!(is_loopback_addr("[::1]:4190"));
        assert!(!is_loopback_addr("0.0.0.0:4190"));
        assert!(!is_loopback_addr("192.168.1.50:4190"));
    }

    #[test]
    fn blocks_path_traversal_and_resolves_index() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("qantara-shell-test-{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        let idx = dir.join("index.html");
        fs::write(&idx, "<!doctype html><title>test</title>").unwrap();

        assert!(resolve_bundle_asset(&dir, "/").is_some());
        assert!(resolve_bundle_asset(&dir, "/desktop/").is_some());
        assert!(resolve_bundle_asset(&dir, "/../etc/passwd").is_none());
        assert!(resolve_bundle_asset(&dir, "/index.html\0.png").is_none());
        assert!(build_self_check_json(&dir, "127.0.0.1:0", "127.0.0.1:4199").is_ok());
        assert!(build_self_check_json(&dir, "0.0.0.0:4199", "127.0.0.1:4199").is_err());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn returns_required_security_headers() {
        let hdrs = security_headers();
        assert!(hdrs.contains(&("X-Content-Type-Options", "nosniff")));
        assert!(hdrs.contains(&("X-Frame-Options", "DENY")));
    }
}
