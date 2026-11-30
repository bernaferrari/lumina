//! macOS discovery uses mDNSResponder, sharing the system's Bonjour cache and
//! interface handling instead of competing with it for multicast sockets.
use std::collections::{HashMap, HashSet};
use std::ffi::{CStr, CString, c_char, c_void};
use std::net::Ipv4Addr;
use std::sync::mpsc::{self, Sender};
use std::time::{Duration, Instant};

use lumina_core::error::{LuminaError, Result};
use mdns_sd::{ResolvedService, ServiceInfo, TxtProperties, TxtProperty};

use super::DiscoveredHost;

type Ref = *mut c_void;
type BrowseCallback = unsafe extern "C" fn(
    Ref,
    u32,
    u32,
    i32,
    *const c_char,
    *const c_char,
    *const c_char,
    *mut c_void,
);
type ResolveCallback = unsafe extern "C" fn(
    Ref,
    u32,
    u32,
    i32,
    *const c_char,
    *const c_char,
    u16,
    u16,
    *const u8,
    *mut c_void,
);
type AddressCallback = unsafe extern "C" fn(
    Ref,
    u32,
    u32,
    i32,
    *const c_char,
    *const libc::sockaddr,
    u32,
    *mut c_void,
);

#[link(name = "System")]
unsafe extern "C" {
    fn DNSServiceBrowse(
        reference: *mut Ref,
        flags: u32,
        interface: u32,
        kind: *const c_char,
        domain: *const c_char,
        callback: BrowseCallback,
        context: *mut c_void,
    ) -> i32;
    fn DNSServiceResolve(
        reference: *mut Ref,
        flags: u32,
        interface: u32,
        name: *const c_char,
        kind: *const c_char,
        domain: *const c_char,
        callback: ResolveCallback,
        context: *mut c_void,
    ) -> i32;
    fn DNSServiceGetAddrInfo(
        reference: *mut Ref,
        flags: u32,
        interface: u32,
        protocol: u32,
        hostname: *const c_char,
        callback: AddressCallback,
        context: *mut c_void,
    ) -> i32;
    fn DNSServiceRefSockFD(reference: Ref) -> i32;
    fn DNSServiceProcessResult(reference: Ref) -> i32;
    fn DNSServiceRefDeallocate(reference: Ref);
}

struct Handle(Ref);
impl Handle {
    fn start(start: impl FnOnce(*mut Ref) -> i32) -> Result<Self> {
        let mut reference = std::ptr::null_mut();
        let error = start(&mut reference);
        if error != 0 || reference.is_null() {
            return Err(failure(error));
        }
        Ok(Self(reference))
    }
}
impl Drop for Handle {
    fn drop(&mut self) {
        // SAFETY: only a successful DNSService call constructs a Handle. We
        // cancel it before dropping its callback context; no callback survives.
        unsafe { DNSServiceRefDeallocate(self.0) };
    }
}
fn failure(code: i32) -> LuminaError {
    LuminaError::Transport(format!("Bonjour discovery failed ({code})"))
}
fn cstring(value: &str) -> Result<CString> {
    CString::new(value).map_err(|_| failure(-65540))
}

struct Context {
    sender: Sender<Event>,
    key: String,
}
struct Query {
    // Fields drop in declaration order: cancel callbacks before freeing context.
    handle: Handle,
    context: Box<Context>,
}
impl Query {
    fn start(
        sender: &Sender<Event>,
        key: String,
        start: impl FnOnce(*mut Ref, *mut c_void) -> i32,
    ) -> Result<Self> {
        let mut context = Box::new(Context {
            sender: sender.clone(),
            key,
        });
        let pointer = (&mut *context as *mut Context).cast::<c_void>();
        let handle = Handle::start(|reference| start(reference, pointer))?;
        Ok(Self { handle, context })
    }
}

enum Event {
    Found {
        add: bool,
        interface: u32,
        name: String,
        kind: String,
        domain: String,
    },
    Resolved {
        key: String,
        interface: u32,
        hostname: String,
        port: u16,
        txt: Vec<TxtProperty>,
    },
    Address {
        key: String,
        add: bool,
        address: Ipv4Addr,
    },
    Error {
        key: String,
        code: i32,
    },
}

// SAFETY: mDNSResponder supplies valid callback pointers for the duration of
// DNSServiceProcessResult. Callbacks only copy records into an owned channel;
// they neither mutate the query collection nor retain borrowed C memory.
unsafe fn text(value: *const c_char) -> String {
    if value.is_null() {
        String::new()
    } else {
        unsafe { CStr::from_ptr(value) }
            .to_string_lossy()
            .into_owned()
    }
}
unsafe fn context<'a>(value: *mut c_void) -> &'a Context {
    unsafe { &*value.cast::<Context>() }
}
unsafe extern "C" fn found(
    _: Ref,
    flags: u32,
    interface: u32,
    error: i32,
    name: *const c_char,
    kind: *const c_char,
    domain: *const c_char,
    value: *mut c_void,
) {
    let context = unsafe { context(value) };
    let event = if error != 0 {
        Event::Error {
            key: context.key.clone(),
            code: error,
        }
    } else {
        Event::Found {
            add: flags & 2 != 0,
            interface,
            name: unsafe { text(name) },
            kind: unsafe { text(kind) },
            domain: unsafe { text(domain) },
        }
    };
    let _ = context.sender.send(event);
}
unsafe extern "C" fn resolved(
    _: Ref,
    _: u32,
    interface: u32,
    error: i32,
    _: *const c_char,
    hostname: *const c_char,
    port: u16,
    length: u16,
    txt: *const u8,
    value: *mut c_void,
) {
    let context = unsafe { context(value) };
    let event = if error != 0 {
        Event::Error {
            key: context.key.clone(),
            code: error,
        }
    } else {
        let bytes = if length == 0 || txt.is_null() {
            &[]
        } else {
            unsafe { std::slice::from_raw_parts(txt, length as usize) }
        };
        Event::Resolved {
            key: context.key.clone(),
            interface,
            hostname: unsafe { text(hostname) },
            port: u16::from_be(port),
            txt: TxtProperties::from(bytes).iter().cloned().collect(),
        }
    };
    let _ = context.sender.send(event);
}
unsafe extern "C" fn address(
    _: Ref,
    flags: u32,
    _: u32,
    error: i32,
    _: *const c_char,
    address: *const libc::sockaddr,
    _: u32,
    value: *mut c_void,
) {
    let context = unsafe { context(value) };
    if error != 0 {
        let _ = context.sender.send(Event::Error {
            key: context.key.clone(),
            code: error,
        });
        return;
    }
    if address.is_null() || unsafe { (*address).sa_family as i32 } != libc::AF_INET {
        return;
    }
    let ip = unsafe { &*address.cast::<libc::sockaddr_in>() };
    let _ = context.sender.send(Event::Address {
        key: context.key.clone(),
        add: flags & 2 != 0,
        address: Ipv4Addr::from(ip.sin_addr.s_addr.to_ne_bytes()),
    });
}

struct Record {
    name: String,
    hostname: String,
    port: u16,
    txt: Vec<TxtProperty>,
    addresses: HashSet<Ipv4Addr>,
}
impl Record {
    fn resolved(&self, kind: &str) -> Option<ResolvedService> {
        let addresses = self
            .addresses
            .iter()
            .map(ToString::to_string)
            .collect::<Vec<_>>()
            .join(",");
        ServiceInfo::new(
            kind,
            &self.name,
            &self.hostname,
            addresses.as_str(),
            self.port,
            self.txt.clone(),
        )
        .ok()
        .map(ServiceInfo::as_resolved_service)
    }
}

pub(super) fn browse(
    kind: &str,
    timeout: Duration,
    map: fn(&ResolvedService) -> Vec<DiscoveredHost>,
) -> Result<Vec<DiscoveredHost>> {
    let (sender, receiver) = mpsc::channel();
    let kind_c = cstring(kind.strip_suffix(".local.").unwrap_or(kind))?;
    let mut queries = vec![Query::start(
        &sender,
        String::new(),
        |reference, context| {
            // SAFETY: strings remain alive through this synchronous API call; DNS-SD
            // copies its inputs and only calls back while the owned Query is polled.
            unsafe {
                DNSServiceBrowse(
                    reference,
                    0,
                    0,
                    kind_c.as_ptr(),
                    std::ptr::null(),
                    found,
                    context,
                )
            }
        },
    )?];
    let mut instances = HashMap::new();
    let mut records = HashMap::<String, Record>::new();
    let mut address_queries = HashSet::new();
    let started = Instant::now();
    while let Some(remaining) = timeout.checked_sub(started.elapsed()) {
        let mut fds: Vec<_> = queries
            .iter()
            .map(|query| libc::pollfd {
                // SAFETY: Handle owns a live DNSServiceRef until the scan exits.
                fd: unsafe { DNSServiceRefSockFD(query.handle.0) },
                events: libc::POLLIN,
                revents: 0,
            })
            .collect();
        if fds.iter().any(|fd| fd.fd < 0) {
            return Err(failure(-65563));
        }
        // SAFETY: poll receives the live contiguous array and its exact length.
        let ready = unsafe {
            libc::poll(
                fds.as_mut_ptr(),
                fds.len() as libc::nfds_t,
                remaining.as_millis().clamp(1, 100) as i32,
            )
        };
        if ready < 0 {
            if std::io::Error::last_os_error().kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(failure(-65563));
        }
        for (query, fd) in queries.iter().zip(fds) {
            if fd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
                return Err(failure(-65563));
            }
            if fd.revents & libc::POLLIN != 0 {
                // SAFETY: the fd is readable; callbacks write only to the channel
                // and their boxed context stays alive until Handle cancellation.
                let error = unsafe { DNSServiceProcessResult(query.handle.0) };
                if error != 0 {
                    return Err(failure(error));
                }
            }
        }
        while let Ok(event) = receiver.try_recv() {
            match event {
                Event::Error { key, code } => {
                    // A missing address for one service is not a failed browse.
                    // System/policy failures are authoritative backend errors.
                    if key.is_empty() || matches!(code, -65555 | -65563 | -65570) {
                        return Err(failure(code));
                    }
                }
                Event::Found {
                    add,
                    interface,
                    name,
                    kind,
                    domain,
                } => {
                    let key = format!("{interface}:{name}:{kind}:{domain}");
                    if !add {
                        instances.remove(&key);
                        records.remove(&key);
                        address_queries.remove(&key);
                        queries.retain(|query| query.context.key != key);
                    } else if !instances.contains_key(&key) && instances.len() < 32 {
                        let (name_c, kind_c, domain_c) =
                            (cstring(&name)?, cstring(&kind)?, cstring(&domain)?);
                        let query =
                            Query::start(&sender, key.clone(), |reference, context| unsafe {
                                DNSServiceResolve(
                                    reference,
                                    0,
                                    interface,
                                    name_c.as_ptr(),
                                    kind_c.as_ptr(),
                                    domain_c.as_ptr(),
                                    resolved,
                                    context,
                                )
                            })?;
                        instances.insert(key, name);
                        queries.push(query);
                    }
                }
                Event::Resolved {
                    key,
                    interface,
                    hostname,
                    port,
                    txt,
                } => {
                    let Some(name) = instances.get(&key) else {
                        continue;
                    };
                    let addresses = records
                        .get(&key)
                        .filter(|record| record.hostname == hostname)
                        .map(|record| record.addresses.clone())
                        .unwrap_or_default();
                    records.insert(
                        key.clone(),
                        Record {
                            name: name.clone(),
                            hostname: hostname.clone(),
                            port,
                            txt,
                            addresses,
                        },
                    );
                    if address_queries.insert(key.clone()) {
                        let hostname_c = cstring(&hostname)?;
                        queries.push(Query::start(&sender, key, |reference, context| unsafe {
                            DNSServiceGetAddrInfo(
                                reference,
                                0,
                                interface,
                                1,
                                hostname_c.as_ptr(),
                                address,
                                context,
                            )
                        })?);
                    }
                }
                Event::Address { key, add, address } => {
                    if let Some(record) = records.get_mut(&key) {
                        if add {
                            record.addresses.insert(address);
                        } else {
                            record.addresses.remove(&address);
                        }
                    }
                }
            }
        }
    }
    let mut hosts: Vec<_> = records
        .values()
        .filter_map(|record| record.resolved(kind))
        .flat_map(|record| map(&record))
        .collect();
    hosts.sort_by(|a, b| (&a.id, &a.address, a.port).cmp(&(&b.id, &b.address, b.port)));
    hosts.dedup_by(|a, b| a.id == b.id && a.address == b.address && a.port == b.port);
    Ok(hosts)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn system_callbacks_copy_txt_and_decode_network_byte_order() {
        let (sender, receiver) = mpsc::channel();
        let mut context = Context {
            sender,
            key: "native".into(),
        };
        let pointer = (&mut context as *mut Context).cast();
        let hostname = CString::new("omarchy.local.").unwrap();
        let txt = b"\x0cid=cert_test";
        unsafe {
            resolved(
                std::ptr::null_mut(),
                0,
                14,
                0,
                std::ptr::null(),
                hostname.as_ptr(),
                4434u16.to_be(),
                txt.len() as u16,
                txt.as_ptr(),
                pointer,
            );
        }
        let Event::Resolved { key, port, txt, .. } = receiver.recv().unwrap() else {
            panic!("resolved record")
        };
        assert_eq!(key, "native");
        assert_eq!(port, 4434);
        let service = ServiceInfo::new(
            super::super::SERVICE_TYPE,
            "native",
            "omarchy.local.",
            "",
            port,
            txt,
        )
        .unwrap();
        assert_eq!(service.get_property_val_str("id"), Some("cert_test"));
        let mut ip: libc::sockaddr_in = unsafe { std::mem::zeroed() };
        ip.sin_len = std::mem::size_of::<libc::sockaddr_in>() as u8;
        ip.sin_family = libc::AF_INET as u8;
        ip.sin_addr.s_addr = u32::from_ne_bytes([192, 168, 18, 205]);
        unsafe {
            address(
                std::ptr::null_mut(),
                2,
                14,
                0,
                hostname.as_ptr(),
                (&ip as *const libc::sockaddr_in).cast(),
                120,
                pointer,
            );
        }
        let Event::Address { add, address, .. } = receiver.recv().unwrap() else {
            panic!("address record")
        };
        assert!(add);
        assert_eq!(address, Ipv4Addr::new(192, 168, 18, 205));
    }

    #[test]
    fn system_callback_reports_failure_instead_of_a_successful_empty_scan() {
        let (sender, receiver) = mpsc::channel();
        let mut context = Context {
            sender,
            key: String::new(),
        };
        unsafe {
            found(
                std::ptr::null_mut(),
                0,
                0,
                -65570,
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                (&mut context as *mut Context).cast(),
            );
        }
        assert!(matches!(
            receiver.recv().unwrap(),
            Event::Error { code: -65570, .. }
        ));
    }
}
