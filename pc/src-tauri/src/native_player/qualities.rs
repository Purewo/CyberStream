// CyberStream PC 原生播放器 · 清晰度档位按需获取。
//
// GET /api/v1/resources/{resource_id}/streaming-qualities
// 只在用户打开当前资源的清晰度菜单时请求一次，走独立线程 + 播放票据，跟
// online_subs 一致。结果只存在本次播放窗口的 state 里，不落盘、不跨会话。

use std::sync::mpsc::Sender;

use crate::native_player::meta::QualityMeta;
use crate::native_player::online_subs::{append_ticket, urlencode};

pub struct QualitiesReady {
    pub resource_id: String,
    pub result: Result<Vec<QualityMeta>, String>,
}

pub fn spawn_load(api_base: String, resource_id: String, ticket: Option<String>, tx: Sender<QualitiesReady>) {
    let id = resource_id.clone();
    let worker_tx = tx.clone();
    let spawned = std::thread::Builder::new()
        .name("cyberstream-qualities".into())
        .spawn(move || {
            let result = fetch(&api_base, &resource_id, ticket.as_deref());
            // 窗口已关闭时接收端不在了，结果直接丢弃。
            let _ = worker_tx.send(QualitiesReady { resource_id, result });
        });
    if spawned.is_err() {
        let _ = tx.send(QualitiesReady { resource_id: id, result: Err("获取失败".into()) });
    }
}

fn fetch(api_base: &str, resource_id: &str, ticket: Option<&str>) -> Result<Vec<QualityMeta>, String> {
    let resource = format!("{}/api/v1/resources/{resource_id}", api_base.trim_end_matches('/'));
    let url = append_ticket(&format!("{resource}/streaming-qualities"), ticket);
    let failed = |e: reqwest::Error| {
        // without_url：错误信息里不能带票据。
        log::warn!("[native_player] qualities request failed: {}", e.without_url());
        "获取失败".to_string()
    };
    let response = crate::proxy::build_http_client(30).map_err(failed)?.get(&url).send().map_err(failed)?;
    match response.status().as_u16() {
        200 => {}
        401 | 403 => return Err("播放授权已失效".into()),
        status => {
            log::warn!("[native_player] qualities request failed: HTTP {status}");
            return Err("获取失败".into());
        }
    }
    let body: serde_json::Value = response.json().map_err(failed)?;
    let qualities = parse(&body, &resource, ticket);
    if qualities.is_empty() { Err("暂无可用清晰度".into()) } else { Ok(qualities) }
}

/// 只保留 available 的档位。播放地址一律走 stream-transcoded，不用会过期的上游直链。
fn parse(body: &serde_json::Value, resource: &str, ticket: Option<&str>) -> Vec<QualityMeta> {
    if !matches!(body["code"].as_i64(), Some(200 | 20000)) {
        return Vec::new();
    }
    body["data"]["items"].as_array().into_iter().flatten()
        .filter(|item| item["available"].as_bool() == Some(true))
        .filter_map(|item| {
            let resolution = item["resolution"].as_str().filter(|s| !s.is_empty())?;
            Some(QualityMeta {
                resolution: resolution.to_string(),
                label: item["label"].as_str().map(str::to_string),
                url: append_ticket(&format!("{resource}/stream-transcoded?resolution={}", urlencode(resolution)), ticket),
            })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};

    /// 依次用 responses 应答，返回 (地址, 收到的请求行)。
    fn serve(responses: Vec<(u16, &'static str)>) -> (String, std::thread::JoinHandle<Vec<String>>) {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let handle = std::thread::spawn(move || responses.into_iter().map(|(status, body)| {
            let (mut stream, _) = listener.accept().unwrap();
            let mut buffer = [0u8; 4096];
            let n = stream.read(&mut buffer).unwrap();
            write!(stream, "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).unwrap();
            String::from_utf8_lossy(&buffer[..n]).lines().next().unwrap_or_default().to_string()
        }).collect());
        (base, handle)
    }

    const OK: &str = r#"{"code":200,"data":{"default_resolution":"high","items":[
        {"resolution":"high","label":"HD","available":true,"url":"https://upstream.example/x"},
        {"resolution":"4k","available":false}]}}"#;

    #[test]
    fn fetches_available_qualities_with_ticket_and_backend_urls() {
        let (base, server) = serve(vec![(200, OK)]);
        let items = fetch(&base, "r1", Some("t k")).unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].label.as_deref(), Some("HD"));
        assert_eq!(items[0].url, format!("{base}/api/v1/resources/r1/stream-transcoded?resolution=high&ticket=t%20k"));
        assert_eq!(server.join().unwrap(), ["GET /api/v1/resources/r1/streaming-qualities?ticket=t%20k HTTP/1.1"]);
    }

    #[test]
    fn failures_are_reported_and_a_retry_can_succeed() {
        let (base, server) = serve(vec![(502, "{}"), (401, "{}"), (200, r#"{"code":200,"data":{"items":[]}}"#), (200, OK)]);
        assert_eq!(fetch(&base, "r1", None).unwrap_err(), "获取失败");
        assert_eq!(fetch(&base, "r1", None).unwrap_err(), "播放授权已失效");
        assert_eq!(fetch(&base, "r1", None).unwrap_err(), "暂无可用清晰度");
        assert_eq!(fetch(&base, "r1", None).unwrap().len(), 1);
        server.join().unwrap();
    }
}
