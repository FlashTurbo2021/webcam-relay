use rustls::ServerConfig;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject};
use std::collections::HashMap;
use std::env;
use std::error::Error;
use std::fs;
use std::io;
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Semaphore, mpsc, watch};
use tokio::time::timeout;
use tokio_rustls::{TlsAcceptor, server::TlsStream};
use uuid::Uuid;

const MAGIC: u32 = 0x57435231;
const SCOPED_MAGIC: u32 = 0x57435232;
const FRAME: u8 = 1;
const STOP: u8 = 2;
const PING: u8 = 3;
const MAX_CONNECTIONS: usize = 64;
const MAX_ROOM_MEMBERS: usize = 16;
const MAX_FRAME: usize = 65_536;
const MAX_NAL: usize = 8192;
const MAX_NALS: usize = 128;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);
const PACKET_TIMEOUT: Duration = Duration::from_secs(15);

type Packet = Arc<[u8]>;
type Rooms = HashMap<String, Arc<Room>>;

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let args: Vec<_> = env::args_os().skip(1).collect();
    if !(3..=4).contains(&args.len()) {
        return Err(
            "Usage: webcam-relay relay.crt relay.key rooms.properties [bind:port]".into(),
        );
    }
    let certs = CertificateDer::pem_file_iter(&args[0])?.collect::<Result<Vec<_>, _>>()?;
    let key = PrivateKeyDer::from_pem_file(&args[1])?;
    let tls = ServerConfig::builder_with_protocol_versions(&[&rustls::version::TLS13])
        .with_no_client_auth()
        .with_single_cert(certs, key)?;
    let acceptor = TlsAcceptor::from(Arc::new(tls));
    let rooms = Arc::new(load_rooms(Path::new(&args[2]))?);
    let bind = args
        .get(3)
        .and_then(|arg| arg.to_str())
        .unwrap_or("0.0.0.0:25454");
    let listener = TcpListener::bind(bind).await?;
    let slots = Arc::new(Semaphore::new(MAX_CONNECTIONS));
    println!(
        "Webcam relay listening on {} ({} rooms)",
        listener.local_addr()?,
        rooms.len()
    );

    loop {
        let (socket, _) = listener.accept().await?;
        if let Ok(permit) = slots.clone().try_acquire_owned() {
            let rooms = rooms.clone();
            let acceptor = acceptor.clone();
            tokio::spawn(async move {
                let _permit = permit;
                let _ = handle(socket, acceptor, &rooms).await;
            });
        }
    }
}

fn load_rooms(path: &Path) -> io::Result<Rooms> {
    let mut rooms = HashMap::new();
    for (index, line) in fs::read_to_string(path)?.lines().enumerate() {
        let line = line.trim();
        if line.is_empty() || line.starts_with(['#', '!']) {
            continue;
        }
        let (name, token) = line
            .split_once('=')
            .ok_or_else(|| invalid(format!("Expected room=key at line {}", index + 1)))?;
        let name = name.trim();
        let token = token.trim().as_bytes();
        if !valid_room(name.as_bytes()) || !valid_token(token) || rooms.contains_key(name) {
            return Err(invalid(format!("Invalid or duplicate room at line {}", index + 1)));
        }
        rooms.insert(
            name.to_owned(),
            Arc::new(Room {
                token: token.try_into().expect("checked token length"),
                peers: Mutex::new(HashMap::new()),
            }),
        );
    }
    Ok(rooms)
}

async fn handle(socket: TcpStream, acceptor: TlsAcceptor, rooms: &Rooms) -> io::Result<()> {
    socket.set_nodelay(true)?;
    let mut stream = timeout(HANDSHAKE_TIMEOUT, acceptor.accept(socket)).await??;
    let (room, id, scope) = timeout(HANDSHAKE_TIMEOUT, authenticate(&mut stream, rooms)).await??;
    let (outgoing, receiver) = mpsc::channel(64);
    let (evict, mut evicted) = watch::channel(());
    let Some(peer) = room.join(id, scope, outgoing.clone(), evict) else {
        return timeout(HANDSHAKE_TIMEOUT, send_auth(&mut stream, false)).await?;
    };
    timeout(HANDSHAKE_TIMEOUT, send_auth(&mut stream, true)).await??;

    let (reader, writer) = tokio::io::split(stream);
    tokio::select! {
        result = receive(reader, &peer, outgoing) => result,
        result = send(writer, receiver) => result,
        _ = evicted.changed() => Ok(()),
    }
}

async fn authenticate(
    stream: &mut TlsStream<TcpStream>,
    rooms: &Rooms,
) -> io::Result<(Arc<Room>, Uuid, String)> {
    let scoped = match stream.read_u32().await? {
        MAGIC => false,
        SCOPED_MAGIC => true,
        _ => return Err(invalid("Unknown protocol")),
    };
    let room_text = read_ascii(stream, 48).await?;
    let id = Uuid::from_u128(stream.read_u128().await?);
    let token = read_ascii(stream, 64).await?;
    let scope = if scoped {
        let value = read_ascii(stream, 260).await?;
        if value.is_empty() || !value.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(invalid("Invalid Minecraft server address"));
        }
        value
    } else {
        String::new()
    };
    if let Some(room) = rooms.get(&room_text)
        && valid_token(token.as_bytes())
        && bool::from(room.token.as_slice().ct_eq(token.as_bytes()))
    {
        return Ok((room.clone(), id, scope));
    }
    send_auth(stream, false).await?;
    Err(io::Error::new(
        io::ErrorKind::PermissionDenied,
        "Member denied",
    ))
}

async fn read_ascii(stream: &mut TlsStream<TcpStream>, max: usize) -> io::Result<String> {
    let length = usize::from(stream.read_u16().await?);
    if length > max {
        return Err(invalid("Authentication field too long"));
    }
    let mut bytes = vec![0; length];
    stream.read_exact(&mut bytes).await?;
    if !bytes.is_ascii() {
        return Err(invalid("Authentication fields must be ASCII"));
    }
    Ok(String::from_utf8(bytes).expect("checked ASCII"))
}

async fn send_auth(stream: &mut TlsStream<TcpStream>, accepted: bool) -> io::Result<()> {
    stream.write_u8(u8::from(accepted)).await?;
    stream.flush().await
}

async fn receive(
    mut reader: impl AsyncRead + Unpin,
    peer: &Membership,
    outgoing: mpsc::Sender<Packet>,
) -> io::Result<()> {
    let mut budget = Budget::new();
    loop {
        let (kind, frame) = timeout(PACKET_TIMEOUT, read_packet(&mut reader)).await??;
        if !budget.consume(frame.len()) {
            eprintln!("Webcam sender exceeded its rate limit");
            return Err(invalid("Video sender exceeded its rate limit"));
        }
        match kind {
            FRAME => peer.publish(&frame),
            STOP => peer.stop(),
            PING => outgoing
                .try_send(Arc::from([PING]))
                .map_err(|_| invalid("Slow client"))?,
            _ => unreachable!("checked packet type"),
        }
    }
}

async fn read_packet(reader: &mut (impl AsyncRead + Unpin)) -> io::Result<(u8, Vec<u8>)> {
    match reader.read_u8().await? {
        FRAME => {
            let length = reader.read_u32().await? as usize;
            if !(7..=MAX_FRAME).contains(&length) {
                return Err(invalid("Invalid frame size"));
            }
            let mut frame = vec![0; length];
            reader.read_exact(&mut frame).await?;
            validate_frame(&frame)?;
            Ok((FRAME, frame))
        }
        kind @ (PING | STOP) => Ok((kind, Vec::new())),
        _ => Err(invalid("Unknown packet")),
    }
}

fn validate_frame(frame: &[u8]) -> io::Result<()> {
    let mut nals = &frame[4..];
    let mut count = 0;
    while !nals.is_empty() {
        let [first, second, data @ ..] = nals else {
            return Err(invalid("Missing NAL size"));
        };
        let size = usize::from(u16::from_be_bytes([*first, *second]));
        count += 1;
        if !(1..=MAX_NAL).contains(&size) || size > data.len() || count > MAX_NALS {
            return Err(invalid("Invalid NAL length or count"));
        }
        nals = &data[size..];
    }
    Ok(())
}

async fn send(
    mut writer: impl AsyncWrite + Unpin,
    mut queue: mpsc::Receiver<Packet>,
) -> io::Result<()> {
    while let Some(packet) = queue.recv().await {
        timeout(HANDSHAKE_TIMEOUT, async {
            writer.write_all(&packet).await?;
            writer.flush().await
        })
        .await??;
    }
    Ok(())
}

struct Room {
    token: [u8; 64],
    peers: Mutex<HashMap<Uuid, Peer>>,
}

struct Peer {
    scope: String,
    outgoing: mpsc::Sender<Packet>,
    evict: watch::Sender<()>,
    live: bool,
}

impl Room {
    fn join(
        self: &Arc<Self>,
        id: Uuid,
        scope: String,
        outgoing: mpsc::Sender<Packet>,
        evict: watch::Sender<()>,
    ) -> Option<Membership> {
        let mut peers = self.peers.lock().expect("room lock");
        if peers.len() >= MAX_ROOM_MEMBERS {
            return None;
        }
        if let std::collections::hash_map::Entry::Vacant(slot) = peers.entry(id) {
            slot.insert(Peer {
                scope: scope.clone(),
                outgoing,
                evict,
                live: false,
            });
            return Some(Membership {
                room: self.clone(),
                id,
                scope,
            });
        }
        None
    }
}

struct Membership {
    room: Arc<Room>,
    id: Uuid,
    scope: String,
}

impl Membership {
    fn publish(&self, frame: &[u8]) {
        let mut peers = self.room.peers.lock().expect("room lock");
        peers.get_mut(&self.id).expect("active member").live = true;
        let mut packet = Vec::with_capacity(21 + frame.len());
        packet.push(FRAME);
        packet.extend_from_slice(self.id.as_bytes());
        packet.extend_from_slice(&(frame.len() as u32).to_be_bytes());
        packet.extend_from_slice(frame);
        self.broadcast(&peers, packet.into());
    }

    fn stop(&self) {
        let mut peers = self.room.peers.lock().expect("room lock");
        let sender = peers.get_mut(&self.id).expect("active member");
        if std::mem::take(&mut sender.live) {
            self.broadcast_stop(&peers);
        }
    }

    fn broadcast_stop(&self, peers: &HashMap<Uuid, Peer>) {
        let mut packet = [0; 17];
        packet[0] = STOP;
        packet[1..].copy_from_slice(self.id.as_bytes());
        self.broadcast(peers, Arc::from(packet));
    }

    fn broadcast(&self, peers: &HashMap<Uuid, Peer>, packet: Packet) {
        for (id, peer) in peers {
            if *id != self.id && peer.scope == self.scope && peer.outgoing.try_send(packet.clone()).is_err() {
                let _ = peer.evict.send(());
            }
        }
    }
}

impl Drop for Membership {
    fn drop(&mut self) {
        let mut peers = self.room.peers.lock().expect("room lock");
        if peers.remove(&self.id).is_some_and(|peer| peer.live) {
            self.broadcast_stop(&peers);
        }
    }
}

struct Budget {
    last: Instant,
    packets: f64,
    bytes: f64,
}

impl Budget {
    fn new() -> Self {
        Self {
            last: Instant::now(),
            packets: 36.0,
            bytes: 131_072.0,
        }
    }

    fn consume(&mut self, size: usize) -> bool {
        let elapsed = self.last.elapsed().as_secs_f64();
        self.last = Instant::now();
        self.packets = (self.packets + elapsed * 26.0).min(36.0) - 1.0;
        self.bytes = (self.bytes + elapsed * 150_000.0).min(131_072.0) - size as f64;
        self.packets >= 0.0 && self.bytes >= 0.0
    }
}

fn valid_room(room: &[u8]) -> bool {
    (1..=48).contains(&room.len())
        && room
            .iter()
            .all(|&b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn valid_token(token: &[u8]) -> bool {
    token.len() == 64
        && token
            .iter()
            .all(|&b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn invalid(message: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message.into())
}
