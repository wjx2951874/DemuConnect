//! DemuConnect 的原生连接内核（iroh）。
//!
//! 为什么单独用 Rust：跨网直连（打洞、中继回落、换网不断流）在 Kotlin 里手搓过一遍，
//! 探针 + 自建 UDP 隧道 + TURN 拼出来仍然「建了又掉、换网要退出重进」。
//! iroh 把这三件事做在库里，而且是「一条连接、多条路径」，换网是换路不是断链。
//!
//! 这里只暴露最小的一组 JNI 方法。四路双向流固定顺序：
//! 0 控制 / 1 屏幕 / 2 文件 / 3 短信，两边按同样顺序开、同样顺序接。

use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use iroh::endpoint::{presets, Connection, RecvStream, SendStream};
use iroh::{Endpoint, EndpointAddr, SecretKey};
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring};
use jni::JNIEnv;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::runtime::Runtime;

const ALPN: &[u8] = b"demu/connect/1";
const CHANNELS: i32 = 4;

fn runtime() -> &'static Runtime {
    static RT: OnceLock<Runtime> = OnceLock::new();
    RT.get_or_init(|| Runtime::new().expect("tokio runtime"))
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

fn chans() -> &'static Mutex<HashMap<i64, Arc<Chan>>> {
    static M: OnceLock<Mutex<HashMap<i64, Arc<Chan>>>> = OnceLock::new();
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
    chans().lock().unwrap().insert(
        chan,
        Arc::new(Chan {
            send: tokio::sync::Mutex::new(send),
            recv: tokio::sync::Mutex::new(recv),
        }),
    );
    chan_index()
        .lock()
        .unwrap()
        .insert((conn_handle, index), chan);
}

/// 启动端点：按传入的 32 字节种子恢复密钥（空则现生成），并开始接收来连。
/// 返回 node id；Kotlin 侧要存下来，下次用同一把密钥，否则对方按旧 id 拨不进来。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeStart<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    seed_hex: JString<'local>,
) -> jstring {
    let seed: String = env.get_string(&seed_hex).map(|s| s.into()).unwrap_or_default();
    let key = match hex_decode(&seed) {
        Some(bytes) if bytes.len() == 32 => {
            let mut arr = [0u8; 32];
            arr.copy_from_slice(&bytes);
            SecretKey::from_bytes(&arr)
        }
        _ => SecretKey::generate(),
    };

    let built = runtime().block_on(async {
        Endpoint::builder(presets::N0)
            .secret_key(key)
            .alpns(vec![ALPN.to_vec()])
            .bind()
            .await
    });

    match built {
        Ok(ep) => {
            let node_id = ep.id().to_string();
            let ep2 = ep.clone();
            *endpoint_slot().lock().unwrap() = Some(ep);
            runtime().spawn(async move {
                while let Some(pending) = ep2.accept().await {
                    if let Ok(conn) = pending.await {
                        incoming().lock().unwrap().push_back(conn);
                    }
                }
            });
            env.new_string(node_id)
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut())
        }
        Err(_) => std::ptr::null_mut(),
    }
}

/// 按公钥拨号，成功后按固定顺序开好四路流。返回连接句柄；0 表示失败。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeDial<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    node_id: JString<'local>,
) -> jlong {
    let text: String = env.get_string(&node_id).map(|s| s.into()).unwrap_or_default();
    let Ok(target) = text.trim().parse::<iroh::EndpointId>() else {
        return 0;
    };
    let Some(ep) = endpoint_slot().lock().unwrap().clone() else {
        return 0;
    };

    let connected = runtime().block_on(async { ep.connect(EndpointAddr::new(target), ALPN).await });
    let Ok(conn) = connected else { return 0 };

    let handle = next_id();
    conns().lock().unwrap().insert(handle, conn.clone());
    let opened = runtime().block_on(async {
        for index in 0..CHANNELS {
            match conn.open_bi().await {
                Ok((send, recv)) => register(handle, index, send, recv),
                Err(_) => return false,
            }
        }
        true
    });
    if opened {
        handle
    } else {
        conns().lock().unwrap().remove(&handle);
        conn.close(0u32.into(), b"open failed");
        0
    }
}

/// 取一个来连，没有则返回 0。取到后要调 nativePrepareIncoming 接四路流。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeTakeIncoming<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    match incoming().lock().unwrap().pop_front() {
        Some(conn) => {
            let handle = next_id();
            conns().lock().unwrap().insert(handle, conn);
            handle
        }
        None => 0,
    }
}

/// 被动方：按顺序接四路流。返回是否接齐。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativePrepareIncoming<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    let Some(conn) = conns().lock().unwrap().get(&handle).cloned() else {
        return 0;
    };
    let ok = runtime().block_on(async {
        for index in 0..CHANNELS {
            match conn.accept_bi().await {
                Ok((send, recv)) => register(handle, index, send, recv),
                Err(_) => return false,
            }
        }
        true
    });
    if ok { 1 } else { 0 }
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeChan<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    index: jint,
) -> jlong {
    *chan_index()
        .lock()
        .unwrap()
        .get(&(handle, index))
        .unwrap_or(&0)
}

/// 读一段；返回 null 表示对端关闭。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeRead<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    chan: jlong,
    max: jint,
) -> jbyteArray {
    let Some(entry) = chans().lock().unwrap().get(&chan).cloned() else {
        return std::ptr::null_mut();
    };
    let mut buf = vec![0u8; max.max(1) as usize];
    let read = runtime().block_on(async {
        let mut recv = entry.recv.lock().await;
        recv.read(&mut buf).await
    });
    // iroh 的 RecvStream::read 返回 Result<Option<usize>>：None 或 0 都算对端收工。
    match read {
        Ok(Some(n)) if n > 0 => env
            .byte_array_from_slice(&buf[..n])
            .map(|arr| arr.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        _ => std::ptr::null_mut(),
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
    let Some(entry) = chans().lock().unwrap().get(&chan).cloned() else {
        return -1;
    };
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return -1;
    };
    let len = bytes.len();
    let ok = runtime().block_on(async {
        let mut send = entry.send.lock().await;
        send.write_all(&bytes).await.is_ok()
    });
    if ok { len as jint } else { -1 }
}

#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeClose<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if let Some(conn) = conns().lock().unwrap().remove(&handle) {
        conn.close(0u32.into(), b"bye");
    }
    chans().lock().unwrap().clear();
    chan_index().lock().unwrap().retain(|(h, _), _| *h != handle);
}

/// 当前这条连接用的是直连还是中继，附对端地址——界面上的「直连/中继」就当这个读，
/// 不再靠猜。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativePath<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jstring {
    let text = match conns().lock().unwrap().get(&handle).cloned() {
        Some(conn) => {
            let paths = conn.paths();
            match paths.iter().find(|p| p.is_selected()) {
                Some(path) if path.is_relay() => "relay".to_string(),
                Some(path) => format!("direct {}", path.remote_addr()),
                None => "connecting".to_string(),
            }
        }
        None => "closed".to_string(),
    };
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// 自检：确认库链接正常、能生成密钥。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeSelfTest<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let key = SecretKey::generate();
    let text = format!("demulink {} | {}", env!("CARGO_PKG_VERSION"), key.public());
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}