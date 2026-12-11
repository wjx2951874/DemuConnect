//! DemuConnect 的原生连接内核（iroh）。
//!
//! 为什么单独用 Rust：跨网直连（打洞、中继回落、换网不断流）在 Kotlin 里手搓过一遍，
//! 探针 + 自建 UDP 隧道 + TURN 拼出来仍然「建了又掉、换网要退出重进」。
//! iroh 把这三件事做在库里，而且是「一条连接、多条路径」，换网是换路不是断链。
//!
//! 这里只暴露最小的一组 JNI 方法。四路双向流固定顺序：
//! 0 控制 / 1 屏幕 / 2 文件 / 3 短信，两边按同样顺序开、同样顺序接。
//!
//! 重要纪律（0.1.76 起）：**任何一个 JNI 入口都不许把 panic 漏到外面**。
//! 之前 release 用了 panic=abort，iroh 在 Android 上只要有一次任务 panic，
//! 整个进程就被带走，表现是点开就闪退、连日志都来不及看。现在统一 unwind +
//! catch_unwind，panic 转成「返回空值 + 记下错误」，由 nativeLastError 交给界面。

use std::collections::{HashMap, VecDeque};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock};

use iroh::endpoint::{presets, Connection, RecvStream, SendStream};
use iroh::{Endpoint, EndpointAddr, SecretKey, Watcher};
use iroh_mdns_address_lookup::MdnsAddressLookup;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring};
use jni::JNIEnv;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::runtime::Runtime;

const ALPN: &[u8] = b"demu/connect/1";
const CHANNELS: i32 = 4;
/// 逻辑通道号上限（0 控制 / 1 屏幕 / 2 文件 / 3 短信，留余量给以后加）
const MAX_CHANNEL: i32 = 15;

/// 自建中转服务器列表（逗号分隔的 https URL）。
/// 空 = 沿用 n0 官方 relay；国内官方 relay 经常连不上，跨网会一直卡在「打洞失败」。
fn relay_slot() -> &'static Mutex<Vec<String>> {
    static SLOT: OnceLock<Mutex<Vec<String>>> = OnceLock::new();
    SLOT.get_or_init(|| Mutex::new(Vec::new()))
}

/// 把自建 relay 挂到 builder 上；地址解析失败就保持默认，不让端点起不来。
fn apply_relays(builder: iroh::endpoint::Builder) -> iroh::endpoint::Builder {
    let urls = lk(relay_slot()).clone();
    if urls.is_empty() {
        return builder;
    }
    let parsed: Vec<iroh::RelayUrl> = urls
        .iter()
        .filter_map(|u| u.trim().parse::<iroh::RelayUrl>().ok())
        .collect();
    if parsed.is_empty() {
        note("自建中转地址解析失败，继续用默认 relay".to_string());
        return builder;
    }
    note(format!("使用自建中转 {} 台", parsed.len()));
    builder.relay_mode(iroh::RelayMode::custom(parsed))
}

/// 取锁时容忍 poison：上一次 panic 不该让后续每次调用都跟着炸。
fn lk<T>(m: &'static Mutex<T>) -> MutexGuard<'static, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 32 字节种子 -> Ed25519 节点密钥。
fn key_from(raw: &[u8]) -> SecretKey {
    let mut arr = [0u8; 32];
    let n = raw.len().min(32);
    arr[..n].copy_from_slice(&raw[..n]);
    SecretKey::from_bytes(&arr)
}

fn last_error_slot() -> &'static Mutex<String> {
    static E: OnceLock<Mutex<String>> = OnceLock::new();
    E.get_or_init(|| Mutex::new(String::new()))
}

fn record_error(text: String) {
    *lk(last_error_slot()) = text;
}

/// 把一段可能 panic 的逻辑包起来：出错就记一句、返回兜底值，绝不 abort。
fn guard<T>(fallback: T, name: &str, body: impl FnOnce() -> T) -> T {
    match catch_unwind(AssertUnwindSafe(body)) {
        Ok(v) => v,
        Err(payload) => {
            let msg = if let Some(s) = payload.downcast_ref::<&str>() {
                (*s).to_string()
            } else if let Some(s) = payload.downcast_ref::<String>() {
                s.clone()
            } else {
                "未知 panic".to_string()
            };
            record_error(format!("{name}: {msg}"));
            fallback
        }
    }
}

fn runtime() -> Option<&'static Runtime> {
    static RT: OnceLock<Option<Runtime>> = OnceLock::new();
    // 建不出运行时也不再 expect 崩掉，交给上层显示错误。
    RT.get_or_init(|| match Runtime::new() {
        Ok(rt) => Some(rt),
        Err(e) => {
            record_error(format!("tokio 运行时建不起来: {e}"));
            None
        }
    })
    .as_ref()
}

fn endpoint_slot() -> &'static Mutex<Option<Endpoint>> {
    static EP: OnceLock<Mutex<Option<Endpoint>>> = OnceLock::new();
    EP.get_or_init(|| Mutex::new(None))
}

fn conns() -> &'static Mutex<HashMap<i64, Connection>> {
    static M: OnceLock<Mutex<HashMap<i64, Connection>>> = OnceLock::new();
    M.get_or_init(|| Mutex::new(HashMap::new()))
}

fn incoming() -> &'static Mutex<VecDeque<Connection>> {
    static Q: OnceLock<Mutex<VecDeque<Connection>>> = OnceLock::new();
    Q.get_or_init(|| Mutex::new(VecDeque::new()))
}

struct Chan {
    send: tokio::sync::Mutex<SendStream>,
    recv: tokio::sync::Mutex<RecvStream>,
}

fn chans() -> &'static Mutex<HashMap<i64, std::sync::Arc<Chan>>> {
    static M: OnceLock<Mutex<HashMap<i64, std::sync::Arc<Chan>>>> = OnceLock::new();
    M.get_or_init(|| Mutex::new(HashMap::new()))
}

/// (连接句柄, 通道号) -> 通道句柄。
fn chan_index() -> &'static Mutex<HashMap<(i64, i32), i64>> {
    static M: OnceLock<Mutex<HashMap<(i64, i32), i64>>> = OnceLock::new();
    M.get_or_init(|| Mutex::new(HashMap::new()))
}

fn next_id() -> i64 {
    static N: AtomicI64 = AtomicI64::new(1);
    N.fetch_add(1, Ordering::Relaxed)
}

fn hex_decode(text: &str) -> Option<Vec<u8>> {
    let bytes = text.trim().as_bytes();
    if bytes.is_empty() || bytes.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    let mut i = 0;
    while i < bytes.len() {
        let hi = (bytes[i] as char).to_digit(16)?;
        let lo = (bytes[i + 1] as char).to_digit(16)?;
        out.push((hi * 16 + lo) as u8);
        i += 2;
    }
    Some(out)
}

fn register(conn_handle: i64, index: i32, send: SendStream, recv: RecvStream) {
    let chan = next_id();
    lk(chans()).insert(
        chan,
        std::sync::Arc::new(Chan {
            send: tokio::sync::Mutex::new(send),
            recv: tokio::sync::Mutex::new(recv),
        }),
    );
    lk(chan_index()).insert((conn_handle, index), chan);
}

// ---------------------------------------------------------------------------
// 真正的实现体（不对外，panic 由下面的 guard 兜）
// ---------------------------------------------------------------------------

/// 自检信息：给界面看「内核到底走到哪一步」，比一句 timed out 有用得多。
fn diag_slot() -> &'static Mutex<Vec<String>> {
    static D: OnceLock<Mutex<Vec<String>>> = OnceLock::new();
    D.get_or_init(|| Mutex::new(Vec::new()))
}

fn note(text: impl Into<String>) {
    let mut d = lk(diag_slot());
    d.push(text.into());
    if d.len() > 20 {
        d.remove(0);
    }
}

fn start_endpoint(seed_hex: &str) -> Option<String> {
    let raw = match hex_decode(seed_hex) {
        Some(bytes) if bytes.len() == 32 => bytes,
        _ => {
            let fresh = SecretKey::generate();
            fresh.to_bytes().to_vec()
        }
    };
    let rt = runtime()?;
    *lk(diag_slot()) = Vec::new();

    let begin = std::time::Instant::now();
    // 先带 mDNS 试；它失败不能让整个端点起不来，退回只有公网发现的版本。
    let with_mdns = rt.block_on(async {
        apply_relays(Endpoint::builder(presets::N0))
            .secret_key(key_from(&raw))
            .alpns(vec![ALPN.to_vec()])
            // mDNS 局域网发现必须挂在 builder 上：它的 build 内部要拿 tokio 句柄，
            // 在运行时外面调用会直接 panic。挂这里由 iroh 在 bind 过程中完成。
            .address_lookup(
                MdnsAddressLookup::builder()
                    .service_name("demuconnect")
                    .discovery_cadence(std::time::Duration::from_secs(30)),
            )
            .bind()
            .await
    });

    let (built, mdns_ok) = match with_mdns {
        Ok(ep) => (Ok(ep), true),
        Err(e) => {
            note(format!("mDNS 装上失败，退回公网发现：{e}"));
            let plain = rt.block_on(async {
                apply_relays(Endpoint::builder(presets::N0))
                    .secret_key(key_from(&raw))
                    .alpns(vec![ALPN.to_vec()])
                    .bind()
                    .await
            });
            (plain, false)
        }
    };

    match built {
        Ok(ep) => {
            let node_id = ep.id().to_string();
            let ep2 = ep.clone();
            *lk(endpoint_slot()) = Some(ep);
            rt.spawn(async move {
                while let Some(pending) = ep2.accept().await {
                    if let Ok(conn) = pending.await {
                        lk(incoming()).push_back(conn);
                    }
                }
            });
            note(format!(
                "端点就绪 用时 {}ms mDNS={}",
                begin.elapsed().as_millis(),
                if mdns_ok { "开" } else { "关" }
            ));
            record_error(String::new());
            Some(node_id)
        }
        Err(e) => {
            record_error(format!("endpoint bind 失败: {e}"));
            note(format!("endpoint bind 失败：{e}"));
            None
        }
    }
}

fn dial(target_text: &str) -> i64 {
    let Ok(target) = target_text.trim().parse::<iroh::EndpointId>() else {
        record_error("node id 格式不对".to_string());
        return 0;
    };
    let Some(ep) = lk(endpoint_slot()).clone() else {
        record_error("端点还没启动".to_string());
        return 0;
    };
    let Some(rt) = runtime() else { return 0 };
    let connected = rt.block_on(async { ep.connect(EndpointAddr::new(target), ALPN).await });
    let conn = match connected {
        Ok(c) => c,
        Err(e) => {
            record_error(format!("connect 失败: {e}"));
            return 0;
        }
    };
    let handle = next_id();
    lk(conns()).insert(handle, conn.clone());
    // 只开控制流。屏幕/文件/短信这些按需再开——iroh 里没有「端口」，
    // 固定开 4 条的前提是两端都活着并且都按同一顺序开完，任一方慢一点就整条连接作废。
    match rt.block_on(async { open_bi_index(&conn, 0).await }) {
        Ok((index, send, recv)) => {
            register(handle, index, send, recv);
            handle
        }
        Err(e) => {
            lk(conns()).remove(&handle);
            conn.close(0u32.into(), b"open failed");
            record_error(format!("控制流开不出来: {e}"));
            0
        }
    }
}

/// 在已有连接上开一条带通道号的流。
///
/// QUIC 里对端只有在这条流上有数据时才会「看见」它，所以先写 1 字节通道号，
/// 接收侧据此登记，和到达顺序无关。
async fn open_bi_index(
    conn: &Connection,
    index: i32,
) -> Result<(i32, SendStream, RecvStream), String> {
    let (mut send, recv) = conn
        .open_bi()
        .await
        .map_err(|e| format!("open_bi: {e}"))?;
    send.write_all(&[index as u8])
        .await
        .map_err(|e| format!("write head: {e}"))?;
    Ok((index, send, recv))
}

fn path_of(handle: i64) -> String {
    match lk(conns()).get(&handle).cloned() {
        Some(conn) => {
            let paths = conn.paths();
            match paths.iter().find(|p| p.is_selected()) {
                Some(path) if path.is_relay() => "relay".to_string(),
                Some(path) => format!("direct {}", path.remote_addr()),
                None => "connecting".to_string(),
            }
        }
        None => "closed".to_string(),
    }
}

// ---------------------------------------------------------------------------
// JNI 门面：所有入口都只做一件事——把实现体包进 guard
// ---------------------------------------------------------------------------

#[no_mangle]
/// 设置自建中转。必须在 nativeStart 之前调用（端点在 bind 时就把 relay 定下来了）。
/// 传空串等于恢复官方默认 relay。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeSetRelays<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    urls: JString<'local>,
) -> jboolean {
    let text: String = env.get_string(&urls).map(|s| s.into()).unwrap_or_default();
    let list: Vec<String> = text
        .split(',')
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect();
    *lk(relay_slot()) = list;
    1
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeStart<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    seed_hex: JString<'local>,
) -> jstring {
    let seed: String = env.get_string(&seed_hex).map(|s| s.into()).unwrap_or_default();
    let node = guard(None, "nativeStart", move || start_endpoint(&seed));
    match node {
        Some(id) => env
            .new_string(id)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// 上次失败的原文；没失败过就是空串。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeLastError<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let text = lk(last_error_slot()).clone();
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// 内核自检报告：多行文本，给「iroh 测试」失败时一并显示。
/// 家庭中继的真实状态，给自检和界面用。
///
/// 「设备一直离线」最常见的原因不是打洞失败，而是中继根本没连上：
/// 两端不在同一张网络时，必须靠中继交换地址才能开始打洞。
/// 所以这里把 URL / 是否连上 / 最近一次失败原因一起吐出来。
fn relay_status_text() -> String {
    let Some(ep) = lk(endpoint_slot()).clone() else {
        return "-".to_string();
    };
    let status = ep.home_relay_status().get();
    if status.is_empty() {
        // 状态流还没建起来时，至少把配置的 relay 列出来，方便判断「配没配」
        let configured = lk(relay_slot()).clone();
        if configured.is_empty() {
            return "无（未配置 relay）".to_string();
        }
        return format!("{} 尚未建立连接", configured.join(","));
    }
    status
        .iter()
        .map(|s| {
            let url = s.url().to_string();
            if s.is_connected() {
                format!("{url} 已连接")
            } else {
                let err = s
                    .last_error()
                    .map(|e| e.to_string())
                    .unwrap_or_else(|| "连接中".to_string());
                format!("{url} 未连接（{err}）")
            }
        })
        .collect::<Vec<_>>()
        .join(" , ")
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeDiagnose<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let text = guard("自检失败".to_string(), "nativeDiagnose", || {
        let node = match lk(endpoint_slot()).as_ref() {
            Some(ep) => ep.id().to_string(),
            None => "-".to_string(),
        };
        let mut lines = vec![
            format!("node={node}"),
            format!("中继={}", relay_status_text()),
            format!("连接数={}", lk(conns()).len()),
            format!("失败={}", lk(last_error_slot()).clone()),
        ];
        for item in lk(diag_slot()).iter() {
            lines.push(item.clone());
        }
        lines.join(" | ")
    });
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeDial<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    node_id: JString<'local>,
) -> jlong {
    let text: String = env.get_string(&node_id).map(|s| s.into()).unwrap_or_default();
    guard(0, "nativeDial", move || dial(&text))
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeTakeIncoming<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    guard(0, "nativeTakeIncoming", || match lk(incoming()).pop_front() {
        Some(conn) => {
            let handle = next_id();
            lk(conns()).insert(handle, conn);
            handle
        }
        None => 0,
    })
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativePrepareIncoming<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    guard(0, "nativePrepareIncoming", || {
        let Some(conn) = lk(conns()).get(&handle).cloned() else {
            return 0;
        };
        let Some(rt) = runtime() else { return 0 };

        // 后台把这条连接上到来的流一条条收下，读到首字节就知道它是第几路。
        rt.spawn(async move {
            // 一直收：屏幕、文件、短信这些流是对端用到才开的，收满固定条数就退出会让后开的流永远没人接。
            loop {
                let Ok((send, mut recv)) = conn.accept_bi().await else { break };
                let mut head = [0u8; 1];
                if recv.read_exact(&mut head).await.is_err() {
                    break;
                }
                let index = head[0] as i32;
                if !(0..=MAX_CHANNEL).contains(&index) {
                    continue;
                }
                register(handle, index, send, recv);
            }
        });

        // 通道 0（控制面）到了才算这条连接可用；其余通道等上层按需取。
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(15);
        while std::time::Instant::now() < deadline {
            if lk(chan_index()).contains_key(&(handle, 0)) {
                note(format!("连接就绪 通道0 已收 用时{}ms", 0));
                return 1;
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        record_error("等待控制通道超时".to_string());
        0
    })
}

/// 在已有连接上按需开一条通道；已经有就返回已有的。
///
/// 屏幕画面走的就是这条路：以前要么是 4 条全开（跨网必挂），
/// 要么是让桌面端重新连一次 TCP（iroh 没有端口，根本连不上）。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeOpenChannel<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    index: jint,
) -> jlong {
    guard(0, "nativeOpenChannel", || {
        if !(0..=MAX_CHANNEL).contains(&index) {
            record_error(format!("通道号越界: {index}"));
            return 0;
        }
        if let Some(existing) = lk(chan_index()).get(&(handle, index)) {
            return *existing;
        }
        let Some(conn) = lk(conns()).get(&handle).cloned() else {
            record_error("连接不在了，开不了新通道".to_string());
            return 0;
        };
        let Some(rt) = runtime() else { return 0 };
        match rt.block_on(async { open_bi_index(&conn, index).await }) {
            Ok((idx, send, recv)) => {
                register(handle, idx, send, recv);
                *lk(chan_index()).get(&(handle, idx)).unwrap_or(&0)
            }
            Err(e) => {
                record_error(format!("开通道 {index} 失败: {e}"));
                0
            }
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeChan<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    index: jint,
) -> jlong {
    guard(0, "nativeChan", || {
        *lk(chan_index()).get(&(handle, index)).unwrap_or(&0)
    })
}

/// 取走某个通道号上已注册的流（取一次就摘掉，避免轮询重复处理）。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeTakeChannel<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    index: jint,
) -> jlong {
    guard(0, "nativeTakeChannel", || {
        lk(chan_index()).remove(&(handle, index)).unwrap_or(0)
    })
}

/// 读一段；返回 null 表示对端关闭或出错。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeRead<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    chan: jlong,
    max: jint,
) -> jbyteArray {
    let data = guard(None, "nativeRead", || {
        let Some(entry) = lk(chans()).get(&chan).cloned() else {
            return None;
        };
        let Some(rt) = runtime() else { return None };
        let mut buf = vec![0u8; max.max(1) as usize];
        let read = rt.block_on(async {
            let mut recv = entry.recv.lock().await;
            recv.read(&mut buf).await
        });
        // iroh 的 RecvStream::read 返回 Result<Option<usize>>：None 或 0 都算对端收工。
        match read {
            Ok(Some(n)) if n > 0 => Some(buf[..n].to_vec()),
            _ => None,
        }
    });
    match data {
        Some(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|arr| arr.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// 写一段，返回写入字节数；-1 表示失败。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeWrite<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    chan: jlong,
    data: JByteArray<'local>,
) -> jint {
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return -1;
    };
    let len = bytes.len();
    let ok = guard(false, "nativeWrite", || {
        let Some(entry) = lk(chans()).get(&chan).cloned() else {
            return false;
        };
        let Some(rt) = runtime() else { return false };
        rt.block_on(async {
            let mut send = entry.send.lock().await;
            send.write_all(&bytes).await.is_ok()
        })
    });
    if ok { len as jint } else { -1 }
}

/// 关掉一条通道：finish 发送侧、stop 接收侧，再从表里摘掉。
/// 文件传输每份文件要开好几条流，传完必须单独回收，不能等到关整条连接。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeReleaseChannel<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    chan: jlong,
) -> jboolean {
    let released = guard(false, "nativeReleaseChannel", || {
        let Some(entry) = lk(chans()).remove(&chan) else {
            return false;
        };
        let Some(rt) = runtime() else { return false };
        rt.block_on(async {
            let mut send = entry.send.lock().await;
            let _ = send.finish();
            drop(send);
            let mut recv = entry.recv.lock().await;
            let _ = recv.stop(0u32.into());
        });
        lk(chan_index()).retain(|_, value| *value != chan);
        true
    });
    if released { 1 } else { 0 }
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeClose<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    guard((), "nativeClose", || {
        if let Some(conn) = lk(conns()).remove(&handle) {
            conn.close(0u32.into(), b"bye");
        }
        lk(chans()).clear();
        lk(chan_index()).retain(|(h, _), _| *h != handle);
    })
}

/// 当前这条连接用的是直连还是中继，附对端地址——界面上的「直连/中继」就当这个读，
/// 不再靠猜。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativePath<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jstring {
    let text = guard("closed".to_string(), "nativePath", move || path_of(handle));
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// 自检：确认库链接正常、密钥能生成。不碰网络，纯粹验证内核活着。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeSelfTest<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let text = guard("demulink 自检失败".to_string(), "nativeSelfTest", || {
        let key = SecretKey::generate();
        format!("demulink {} | {}", env!("CARGO_PKG_VERSION"), key.public())
    });
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}