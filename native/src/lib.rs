//! DemuConnect 的原生连接内核。
//!
//! 为什么要单独的 Rust crate：跨网直连这件事（打洞、中继回落、换网后不重建连接）
//! 用 Kotlin 手搓了四五个类还是不稳；iroh 已经把这些做完了，而它只有 Rust 版。
//! 这里只做一层薄桥接，把「按公钥拨号 + 多路流」暴露给 Android。

use jni::objects::JClass;
use jni::sys::jstring;
use jni::JNIEnv;

/// 返回内核自检信息：证明 iroh 真的被链接进来了，而不是只声明了依赖。
/// 顺便把密钥生成跑一遍——这是后面「按公钥拨号」的地基。
#[no_mangle]
pub extern "system" fn Java_com_handemu_connect_NativeLink_nativeSelfTest<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let key = iroh::SecretKey::generate();
    let node_id = key.public().to_string();
    let text = format!(
        "demulink {} | iroh {} | node {}",
        env!("CARGO_PKG_VERSION"),
        env!("CARGO_PKG_VERSION"),
        &node_id[..16.min(node_id.len())]
    );
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}