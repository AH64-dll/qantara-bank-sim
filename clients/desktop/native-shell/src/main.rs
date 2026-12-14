use qantara_desktop_shell::{
    build_self_check_json, is_loopback_addr, mime_type_for, resolve_bundle_asset, security_headers,
};
use std::env;
use std::fs;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process;
use std::thread;

fn parse_http_request(stream: &mut TcpStream) -> Option<(String, String, Vec<(String, String)>, Vec<u8>)> {
    let mut buf = Vec::new();
    let mut chunk = [0u8; 4096];
    let mut header_end = None;
    while header_end.is_none() {
        let n = stream.read(&mut chunk).ok()?;
        if n == 0 {
            return None;
        }
        buf.extend_from_slice(&chunk[..n]);
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            header_end = Some(pos);
        }
        if buf.len() > 131_072 {
            return None;
        }
    }
    let h_end = header_end?;
    let header_bytes = &buf[..h_end];
    let header_text = String::from_utf8_lossy(header_bytes);
    let mut lines = header_text.split("\r\n");
    let request_line = lines.next()?;
    let mut parts = request_line.split_whitespace();
    let method = parts.next()?.to_string();
    let path = parts.next()?.to_string();

    let mut headers = Vec::new();
    let mut content_length: usize = 0;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim().to_string();
            let val = v.trim().to_string();
            if key.eq_ignore_ascii_case("content-length") {
                content_length = val.parse::<usize>().unwrap_or(0);
            }
            headers.push((key, val));
        }
    }

    let mut body = buf[h_end + 4..].to_vec();
    while body.len() < content_length {
        let n = stream.read(&mut chunk).ok()?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&chunk[..n]);
    }
    body.truncate(content_length);
    Some((method, path, headers, body))
}

fn write_static_response(stream: &mut TcpStream, status: &str, content_type: &str, body: &[u8]) {
    let mut out = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n",
        body.len()
    );
    for (k, v) in security_headers() {
        out.push_str(&format!("{k}: {v}\r\n"));
    }
    out.push_str("\r\n");
    let _ = stream.write_all(out.as_bytes());
    let _ = stream.write_all(body);
}

fn proxy_to_api(
    client: &mut TcpStream,
    upstream_addr: &str,
    method: &str,
    path: &str,
    headers: &[(String, String)],
    body: &[u8],
) {
    let Ok(mut upstream) = TcpStream::connect(upstream_addr) else {
        write_static_response(
            client,
            "502 Bad Gateway",
            "application/json; charset=utf-8",
            br#"{"error":{"code":"UPSTREAM_UNREACHABLE"}}"#,
        );
        return;
    };

    let mut req = format!("{method} {path} HTTP/1.1\r\nHost: {upstream_addr}\r\nConnection: close\r\n");
    for (k, v) in headers {
        if !k.eq_ignore_ascii_case("host") && !k.eq_ignore_ascii_case("connection") {
            req.push_str(&format!("{k}: {v}\r\n"));
        }
    }
    if upstream.write_all(req.as_bytes()).is_err()
        || upstream.write_all(b"\r\n").is_err()
        || upstream.write_all(body).is_err()
    {
        write_static_response(
            client,
            "502 Bad Gateway",
            "application/json; charset=utf-8",
            br#"{"error":{"code":"UPSTREAM_WRITE_FAILED"}}"#,
        );
        return;
    }

    let mut resp_bytes = Vec::new();
    let _ = upstream.read_to_end(&mut resp_bytes);
    if resp_bytes.is_empty() {
        write_static_response(
            client,
            "502 Bad Gateway",
            "application/json; charset=utf-8",
            br#"{"error":{"code":"OFFLINE_UNCERTAIN"}}"#,
        );
        return;
    }
    let _ = client.write_all(&resp_bytes);
}

fn handle_client(mut stream: TcpStream, bundle_dir: &Path, api_upstream: &str) {
    let Some((method, path, headers, body)) = parse_http_request(&mut stream) else {
        return;
    };
    if path.starts_with("/api/") {
        proxy_to_api(&mut stream, api_upstream, &method, &path, &headers, &body);
        return;
    }
    if method != "GET" && method != "HEAD" {
        write_static_response(&mut stream, "405 Method Not Allowed", "text/plain", b"Method Not Allowed");
        return;
    }
    if let Some(asset) = resolve_bundle_asset(bundle_dir, &path) {
        if let Ok(bytes) = fs::read(&asset) {
            let payload = if method == "HEAD" { &[][..] } else { &bytes[..] };
            write_static_response(&mut stream, "200 OK", mime_type_for(&asset), payload);
            return;
        }
    }
    write_static_response(&mut stream, "404 Not Found", "text/plain", b"Not Found");
}

fn main() {
    let args: Vec<String> = env::args().collect();
    let mut bundle_dir = PathBuf::from("../share/www");
    let mut listen = String::from("127.0.0.1:4181");
    let mut api_upstream = String::from("127.0.0.1:4199");
    let mut self_check = false;

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--bundle-dir" if i + 1 < args.len() => {
                bundle_dir = PathBuf::from(&args[i + 1]);
                i += 2;
            }
            "--listen" if i + 1 < args.len() => {
                listen = args[i + 1].clone();
                i += 2;
            }
            "--api-upstream" if i + 1 < args.len() => {
                api_upstream = args[i + 1].clone();
                i += 2;
            }
            "--self-check" => {
                self_check = true;
                i += 1;
            }
            other => {
                eprintln!("Unknown option: {other}");
                process::exit(2);
            }
        }
    }

    if !is_loopback_addr(&listen) || !is_loopback_addr(&api_upstream) {
        eprintln!("Refusing non-loopback address (listen={listen}, api_upstream={api_upstream})");
        process::exit(2);
    }

    if self_check {
        match build_self_check_json(&bundle_dir, &listen, &api_upstream) {
            Ok(json) => {
                println!("{json}");
                return;
            }
            Err(err) => {
                eprintln!("Self-check failed: {err}");
                process::exit(1);
            }
        }
    }

    let listener = TcpListener::bind(&listen).unwrap_or_else(|e| {
        eprintln!("Failed to bind {listen}: {e}");
        process::exit(1);
    });
    let bound = listener.local_addr().unwrap();
    println!("QANTARA_DESKTOP_LISTENING http://{bound} upstream={api_upstream}");

    for stream in listener.incoming().flatten() {
        let dir = bundle_dir.clone();
        let upstream = api_upstream.clone();
        thread::spawn(move || handle_client(stream, &dir, &upstream));
    }
}
