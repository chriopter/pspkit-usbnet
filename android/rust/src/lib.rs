//! The gateway inside the Android app. Android does not let an app search
//! USB: the app asks the user for the PSP, opens it and hands its file
//! descriptor over (`attach`), again after every replug.
//!
//! JNI for `io.github.chriopter.usbnet.Native`:
//! `start()`, `attach(int fd)`, `status()`, `log(long from)`.

use jni_sys::{JNIEnv, jclass, jint, jlong, jstring};
use pspkit_usbnetd::gateway::{Config, Gateway};
use pspkit_usbnetd::logln;
use pspkit_usbnetd::status::{Event, Status};
use pspkit_usbnetd::usb::{Bus, UsbLink};
use pspkit_usbnetd::{log, packet::mac_str};
use std::ffi::CString;
use std::sync::{Arc, Mutex, OnceLock};

static BUS: OnceLock<Arc<Bus>> = OnceLock::new();
static STATUS: Mutex<String> = Mutex::new(String::new());

fn set_status(text: String) {
    *STATUS.lock().unwrap() = text;
}

fn mb(bytes: u64) -> String {
    format!("{:.1} MB", bytes as f64 / 1e6)
}

fn describe(event: &Event) -> Option<String> {
    Some(match event {
        Event::Waiting => "Waiting for the PSP: connect it and choose USB connection".into(),
        Event::NoInterface => "PSP found, but usbnet is not active: enable usbnet.prx and choose Hi-Speed USB".into(),
        Event::Busy => "PSP found, but another program is using it".into(),
        Event::NoAccess => "PSP found, but no access to it".into(),
        Event::Broken => "PSP found, but it cannot be opened: see the log".into(),
        Event::Found(name) => format!("{name} found: start the network connection on the PSP"),
        Event::Lost => "PSP gone: connect it again".into(),
        Event::Connected(ip) => format!("Connected: the PSP is {ip}"),
        Event::Traffic { down, up, connections } => {
            let old = STATUS.lock().unwrap().clone();
            if !old.starts_with("Connected") && !old.starts_with("Online") {
                return None;
            }
            format!("Online: {} down, {} up, {connections} connections", mb(*down), mb(*up))
        }
    })
}

fn jstr(env: *mut JNIEnv, text: &str) -> jstring {
    let c = CString::new(text.replace('\0', " ")).unwrap_or_default();
    // SAFETY: a valid JNIEnv from the VM, for this thread.
    unsafe { ((**env).v1_1.NewStringUTF)(env, c.as_ptr()) }
}

/// Starts the gateway, once; it waits for `attach`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_chriopter_usbnet_Native_start(_env: *mut JNIEnv, _class: jclass) {
    BUS.get_or_init(|| {
        let bus = Arc::new(Bus::external());
        set_status(describe(&Event::Waiting).unwrap());
        let mut cfg = Config::default();
        cfg.status = Status::to(|_, event| {
            if let Some(text) = describe(&event) {
                set_status(text);
            }
        });
        logln!(
            "pspkit-usbnet {} (Android): gateway {}/{} ({}), client {}",
            env!("CARGO_PKG_VERSION"),
            cfg.gateway_ip,
            cfg.prefix_len,
            mac_str(&cfg.gateway_mac),
            cfg.client_ip
        );
        if !bus.usable() {
            set_status("USB cannot be used here: see the log".into());
        }
        let link = UsbLink::new(bus.clone(), cfg.status.clone());
        std::thread::spawn(move || {
            log::set_label(Some(link.label()));
            if let Err(e) = Gateway::new(cfg, Arc::new(link)).and_then(|mut gw| gw.run()) {
                logln!("gateway stopped: {e}");
                set_status(format!("Stopped: {e}"));
            }
        });
        bus
    });
}

/// The PSP, opened by the app (UsbDeviceConnection.getFileDescriptor()).
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_chriopter_usbnet_Native_attach(_env: *mut JNIEnv, _class: jclass, fd: jint) {
    if let Some(bus) = BUS.get() {
        bus.attach(fd);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_chriopter_usbnet_Native_status(env: *mut JNIEnv, _class: jclass) -> jstring {
    jstr(env, &STATUS.lock().unwrap())
}

/// "NEXT\n" and the log's lines from number `from` on.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_chriopter_usbnet_Native_log(env: *mut JNIEnv, _class: jclass, from: jlong) -> jstring {
    let (lines, next) = log::since(from.max(0) as u64);
    let mut text = format!("{next}\n");
    for l in lines {
        text.push_str(&l);
        text.push('\n');
    }
    jstr(env, &text)
}
