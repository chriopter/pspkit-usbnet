//! UDP: DHCP, DNS to the PC's resolvers, and every other datagram through a host socket.

use super::*;

impl Gateway {
    pub(super) fn handle_udp(&mut self, ip: &packet::Ipv4) -> bool {
        let Some(udp) = packet::parse_udp(ip.payload) else { return false };
        if udp.dst_port == dhcp::SERVER_PORT
            && (ip.dst.is_broadcast() || ip.dst == self.cfg.gateway_ip || ip.dst == self.cfg.broadcast())
        {
            return self.handle_dhcp(udp.payload);
        }
        if self.is_broadcast_or_multicast(ip.dst) || udp.dst_port == 0 || udp.src_port == 0 {
            return false;
        }
        let client = SocketAddrV4::new(ip.src, udp.src_port);
        let dst = SocketAddrV4::new(ip.dst, udp.dst_port);
        self.udp_out(client, dst, udp.payload)
    }

    pub(super) fn handle_dhcp(&mut self, payload: &[u8]) -> bool {
        let Some(req) = dhcp::parse(payload) else { return false };
        let lease = dhcp::Lease {
            server: self.cfg.gateway_ip,
            client: self.cfg.client_ip,
            netmask: self.cfg.netmask(),
            broadcast: self.cfg.broadcast(),
            lease_secs: self.cfg.lease_secs,
        };
        let mac = mac_str(req.mac());
        let name = req.hostname.as_ref().map(|h| format!(" \"{h}\"")).unwrap_or_default();
        let action = dhcp::decide(&req, &lease);
        if req.msg_type == Some(dhcp::DISCOVER) {
            // The client's network stack starts over: what it had open is gone.
            self.abort_all("the PSP restarted its network (DHCP DISCOVER)");
        }
        match action {
            dhcp::Action::Ignore => {
                let t = req.msg_type.unwrap_or(0);
                logln!("dhcp: {} from {mac}{name}, not answered", dhcp::type_name(t));
                return true;
            }
            dhcp::Action::Reply(dhcp::OFFER) => {
                logln!("dhcp: DISCOVER from {mac}{name}, offering {}", lease.client);
            }
            dhcp::Action::Reply(dhcp::NAK) => {
                let asked = req.requested_ip.unwrap_or(req.ciaddr);
                logln!("dhcp: REQUEST for {asked} from {mac}{name} refused (NAK)");
            }
            dhcp::Action::Reply(_) if req.msg_type == Some(dhcp::INFORM) => {
                logln!("dhcp: INFORM from {mac}{name} answered");
            }
            dhcp::Action::Reply(_) | dhcp::Action::BootpReply => {
                self.stats.dhcp_leases += 1;
                self.cfg.status.tell(Event::Connected(lease.client));
                logln!(
                    "dhcp: lease {}/{} to {mac}{name} for {} s, router and DNS {}",
                    lease.client,
                    self.cfg.prefix_len,
                    lease.lease_secs,
                    lease.server
                );
            }
        }
        let reply = dhcp::build_reply(&req, &action, &lease);
        // Always broadcast: the client may not have its address yet, and an
        // old BSD client takes a broadcast in every state.
        let frame = packet::build_udp(
            &BROADCAST_MAC,
            &self.cfg.gateway_mac,
            SocketAddrV4::new(self.cfg.gateway_ip, dhcp::SERVER_PORT),
            SocketAddrV4::new(Ipv4Addr::BROADCAST, dhcp::CLIENT_PORT),
            &reply,
        );
        self.emit(&frame);
        true
    }

    pub(super) fn resolvers(&self) -> Vec<SocketAddr> {
        let mut list = match &self.cfg.resolvers {
            Some(r) => r.clone(),
            None => std::fs::read_to_string("/etc/resolv.conf")
                .map(|t| parse_resolv_conf(&t))
                .unwrap_or_default(),
        };
        if list.is_empty() {
            list.push(SocketAddr::new(Ipv4Addr::new(1, 1, 1, 1).into(), 53));
        }
        // One socket per flow, so one address family: that of the first.
        let v4 = list[0].is_ipv4();
        list.retain(|a| a.is_ipv4() == v4);
        list
    }

    pub(super) fn udp_out(&mut self, client: SocketAddrV4, dst: SocketAddrV4, payload: &[u8]) -> bool {
        let dns = *dst.ip() == self.cfg.gateway_ip && dst.port() == 53;
        let key = (client, if dns { dst } else { ANY });
        let now = Instant::now();
        if !self.flows.contains_key(&key) {
            if self.flows.len() >= MAX_FLOWS {
                let oldest = self.flows.iter().min_by_key(|(_, f)| f.last).map(|(k, _)| *k);
                if let Some(k) = oldest {
                    self.remove_flow(&k);
                }
            }
            let targets = if dns { self.resolvers() } else { Vec::new() };
            let bind: SocketAddr = match targets.first() {
                Some(t) if t.is_ipv6() => (Ipv6Addr::UNSPECIFIED, 0).into(),
                _ => (Ipv4Addr::UNSPECIFIED, 0).into(),
            };
            // The PSP's own port number if it is free here, as home routers
            // keep it: games tell their server the port they send from and
            // are answered there, not at whatever port the datagram came from.
            let same_port = SocketAddr::from((Ipv4Addr::UNSPECIFIED, client.port()));
            let token = self.new_token(Owner::Udp(key));
            let bound = if dns { UdpSocket::bind(bind) } else { UdpSocket::bind(same_port).or_else(|_| UdpSocket::bind(bind)) };
            let made = bound.and_then(|mut sock| {
                if dns {
                    sock.connect(targets[0])?;
                }
                self.poll.registry().register(&mut sock, token, Interest::READABLE)?;
                Ok(sock)
            });
            match made {
                Ok(sock) => {
                    let name = if dns { packet::dns_name(payload) } else { String::new() };
                    if dns {
                        logln!("dns: {client} asks for {name}");
                    } else {
                        let port = sock.local_addr().map_or(0, |a| a.port());
                        logln!("udp: {client} opens port {port} of this computer");
                    }
                    let flow = Flow {
                        sock,
                        token,
                        targets,
                        target: 0,
                        dns,
                        sent: 0,
                        got: 0,
                        seen: Vec::new(),
                        last: now,
                        waiting_since: None,
                        query: Vec::new(),
                        name,
                        asked_system: false,
                    };
                    self.flows.insert(key, flow);
                }
                Err(e) => {
                    self.tokens.remove(&token);
                    logln!("udp: {client} -> {dst}: no socket: {e}");
                    return true;
                }
            }
        }
        let to = self.host_addr(dst);
        let flow = self.flows.get_mut(&key).unwrap();
        flow.last = now;
        let sent = if dns {
            self.stats.dns_queries += 1;
            match flow.waiting_since {
                // The same query again, still unanswered: try the next resolver.
                Some(since) if now - since >= DNS_RETRY_OTHER && flow.targets.len() > 1 => {
                    flow.target = (flow.target + 1) % flow.targets.len();
                    let _ = flow.sock.connect(flow.targets[flow.target]);
                    flow.waiting_since = Some(now);
                }
                Some(_) => {}
                None => {
                    // A new query: the system has not been asked for it.
                    flow.waiting_since = Some(now);
                    flow.asked_system = false;
                }
            }
            flow.query = payload.to_vec();
            flow.sock.send(payload)
        } else {
            if !flow.seen.contains(&dst) && flow.seen.len() < 64 {
                flow.seen.push(dst);
                logln!("udp: {client} -> {dst}");
            }
            flow.sock.send_to(payload, to)
        };
        match sent {
            Ok(_) => {
                flow.sent += 1;
                self.stats.udp_out += 1;
            }
            Err(e) if dns && flow.sent == 0 => {
                // The first query of a flow could not be sent: say why, once.
                logln!("dns: cannot send to {}: {e}", flow.targets[flow.target]);
            }
            Err(e) => {
                if self.cfg.verbose {
                    logln!("udp: {client} -> {dst}: {e}");
                }
            }
        }
        if dns && self.system_dns && !self.flows[&key].asked_system {
            self.ask_system(key);
        }
        true
    }

    /// Asks this computer's own resolver for the name in a flow's query, in
    /// a thread of its own; the answer comes back through `system_answers`.
    pub(super) fn ask_system(&mut self, key: ConnKey) {
        let Some(flow) = self.flows.get_mut(&key) else { return };
        flow.asked_system = true;
        let query = flow.query.clone();
        let Some(name) = packet::dns_a_question(&query) else { return };
        if self.system_running.load(Ordering::SeqCst) >= SYSTEM_LOOKUPS {
            return;
        }
        if !self.system_dns {
            let to: Vec<String> = flow.targets.iter().map(|t| t.to_string()).collect();
            logln!("dns: no answer for {name} from {} yet, asking this computer's own resolver", to.join(", "));
        }
        let (tx, waker, running) = (self.system_tx.clone(), self.waker.clone(), self.system_running.clone());
        running.fetch_add(1, Ordering::SeqCst);
        let label = log::label();
        let spawned = std::thread::Builder::new().name("dns-system".into()).spawn(move || {
            log::set_label(label);
            use std::net::ToSocketAddrs;
            let answer = match (name.as_str(), 0).to_socket_addrs() {
                Ok(addrs) => {
                    let mut v4: Vec<Ipv4Addr> = Vec::new();
                    for a in addrs {
                        if let IpAddr::V4(ip) = a.ip()
                            && !v4.contains(&ip)
                        {
                            v4.push(ip);
                        }
                    }
                    packet::dns_a_answer(&query, &v4)
                }
                Err(e) => {
                    logln!("dns: this computer cannot resolve {name} either: {e}");
                    None
                }
            };
            if let Some(a) = answer {
                let _ = tx.send((key, a));
                let _ = waker.wake();
            }
            running.fetch_sub(1, Ordering::SeqCst);
        });
        if spawned.is_err() {
            self.system_running.fetch_sub(1, Ordering::SeqCst);
        }
    }

    /// What this computer's own resolver answered goes to the PSP.
    pub(super) fn system_answers(&mut self) {
        while let Ok((key, answer)) = self.system_rx.try_recv() {
            let (client, from) = key;
            match self.flows.get_mut(&key) {
                // Answered already, by a resolver: the PSP has its address.
                Some(flow) if flow.waiting_since.is_none() && flow.got > 0 => continue,
                Some(flow) => {
                    flow.waiting_since = None;
                    flow.got += 1;
                }
                None => continue,
            }
            if !self.system_dns {
                self.system_dns = true;
                logln!(
                    "dns: this computer's own resolver answers where {} does not; it is asked at once from now on \
                     (a VPN or firewall may block DNS to the others; --dns IP picks another)",
                    self.resolvers().iter().map(|t| t.to_string()).collect::<Vec<_>>().join(", ")
                );
            }
            self.stats.dns_answers += 1;
            self.stats.udp_in += 1;
            let mac = self.client_mac.unwrap_or(BROADCAST_MAC);
            let frame = packet::build_udp(&mac, &self.cfg.gateway_mac, from, client, &answer);
            self.emit(&frame);
        }
    }

    pub(super) fn remove_flow(&mut self, key: &ConnKey) {
        if let Some(flow) = self.flows.remove(key) {
            self.tokens.remove(&flow.token);
            if !flow.dns {
                logln!("udp: {} closed: {} datagrams out, {} in", key.0, flow.sent, flow.got);
            } else if flow.got == 0 {
                let to: Vec<String> = flow.targets.iter().map(|t| t.to_string()).collect();
                logln!(
                    "dns: {} went unanswered ({} queries to {}{})",
                    flow.name,
                    flow.sent,
                    to.join(", "),
                    if flow.asked_system { ", and this computer's own resolver" } else { "" }
                );
            }
        }
    }

    pub(super) fn on_udp_readable(&mut self, key: ConnKey) {
        let (client, dst) = key;
        let mac = self.client_mac.unwrap_or(BROADCAST_MAC);
        let gateway_ip = self.cfg.gateway_ip;
        let mut buf = std::mem::take(&mut self.scratch);
        let mut frames = Vec::new();
        if let Some(flow) = self.flows.get_mut(&key) {
            let mut errors = 0;
            loop {
                if frames.len() == UDP_BURST {
                    // Not empty yet: ask to be told again, others first.
                    let _ = self.poll.registry().reregister(&mut flow.sock, flow.token, Interest::READABLE);
                    break;
                }
                let got = if flow.dns {
                    flow.sock.recv(&mut buf).map(|n| (n, Some(dst)))
                } else {
                    // From anyone. This computer is 10.77.0.1 to the PSP, always:
                    // one fixed name, so nothing has to be remembered per sender.
                    flow.sock.recv_from(&mut buf).map(|(n, from)| match from {
                        SocketAddr::V4(a) if a.ip().is_loopback() => {
                            (n, Some(SocketAddrV4::new(gateway_ip, a.port())))
                        }
                        SocketAddr::V4(a) => (n, Some(a)),
                        SocketAddr::V6(_) => (n, None),
                    })
                };
                match got {
                    Ok((n, _)) if n > packet::MAX_UDP_PAYLOAD => {
                        logln!("udp: {n} byte datagram for {client} is too big, dropped");
                    }
                    Ok((_, None)) => {}
                    Ok((n, Some(from))) => {
                        flow.waiting_since = None;
                        if flow.dns {
                            self.stats.dns_answers += 1;
                        }
                        if !flow.dns && !flow.seen.contains(&from) && flow.seen.len() < 64 {
                            flow.seen.push(from);
                            logln!("udp: {client} <- {from}, not sent to before");
                        }
                        flow.got += 1;
                        self.stats.udp_in += 1;
                        frames.push(packet::build_udp(
                            &mac,
                            &self.cfg.gateway_mac,
                            from,
                            client,
                            &buf[..n],
                        ));
                    }
                    Err(e) if is_would_block(&e) => break,
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                    Err(_) => {
                        // For instance "connection refused" from an ICMP error.
                        errors += 1;
                        if errors > 8 {
                            break;
                        }
                    }
                }
            }
        }
        self.scratch = buf;
        for f in frames {
            self.emit(&f);
        }
    }
}
