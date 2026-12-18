//! Bounded, seekable HTTP input for the isolated clear replay comparison.
use std::{
    collections::VecDeque,
    io::{self, BufRead, BufReader, Read, Write},
    net::{Ipv4Addr, SocketAddr, SocketAddrV4, TcpStream},
    sync::atomic::{AtomicBool, Ordering},
    time::{Duration, Instant},
};

const BLOCK: usize = 1024 * 1024;
const HEADER_LIMIT: usize = 8 * 1024;
const CONNECT_TIMEOUT: Duration = Duration::from_millis(500);
const POLL_TIMEOUT: Duration = Duration::from_millis(100);

pub(super) struct LoopbackReader {
    address: SocketAddr,
    path: String,
    size: usize,
    requests: u8,
    blocks: VecDeque<(usize, Vec<u8>)>,
    deadline: Instant,
}

impl LoopbackReader {
    pub(super) fn new(url: &str, size: usize) -> Option<Self> {
        let (port, path) = url.strip_prefix("http://127.0.0.1:")?.split_once('/')?;
        let port = port.parse::<u16>().ok().filter(|p| *p != 0)?;
        let token = path.strip_suffix(".mp4")?;
        if !(1..=64_000_000).contains(&size) || token.len() != 36 ||
            !token.bytes().enumerate().all(|(i, b)| if matches!(i, 8 | 13 | 18 | 23) {
                b == b'-'
            } else { b.is_ascii_digit() || (b'a'..=b'f').contains(&b) }) {
            return None;
        }
        Some(Self {
            address: SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::LOCALHOST, port)),
            path: format!("/{path}"), size, requests: 0, blocks: VecDeque::with_capacity(2),
            deadline: Instant::now() + Duration::from_secs(14),
        })
    }

    pub(super) fn read_at(&mut self, offset: usize, output: &mut [u8], closed: &AtomicBool) -> io::Result<usize> {
        let bytes = self.size.saturating_sub(offset).min(output.len());
        let mut copied = 0;
        while copied < bytes {
            self.active(closed)?;
            let position = offset + copied;
            if let Some(index) = self.blocks.iter().position(|(cached, data)| {
                position >= *cached && position - *cached < data.len()
            }) {
                let block = self.blocks.remove(index).ok_or_else(invalid_response)?;
                self.blocks.push_front(block);
            } else {
                // MP4 extractors seek directly to trailing metadata. Rounding
                // that request down can wait for the last unpublished frames.
                let start = if position < BLOCK { 0 } else { position };
                let end = self.blocks.iter().map(|(offset, _)| *offset)
                    .filter(|offset| *offset > position).min().unwrap_or(self.size)
                    .min(start + BLOCK);
                if self.blocks.len() == 2 { self.blocks.pop_back(); }
                let block = self.fetch(start, end, closed)?;
                self.blocks.push_front((start, block));
            }
            let (start, block) = self.blocks.front().ok_or_else(invalid_response)?;
            let within = position - start;
            let count = (bytes - copied).min(block.len() - within);
            output[copied..copied + count].copy_from_slice(&block[within..within + count]);
            copied += count;
        }
        Ok(bytes)
    }

    pub(super) fn available_at(&self, offset: u64) -> usize {
        let Ok(offset) = usize::try_from(offset) else { return 0; };
        let Some((start, data)) = self.blocks.iter().find(|(start, data)| {
            offset >= *start && offset - *start < data.len()
        }) else { return 0; };
        let end = start + data.len();
        let next = self.blocks.iter().find(|(start, _)| *start == end).map_or(0, |(_, data)| data.len());
        end - offset + next
    }

    fn fetch(&mut self, start: usize, end: usize, closed: &AtomicBool) -> io::Result<Vec<u8>> {
        let mut block = vec![0; end - start];
        let mut filled = 0;
        for _ in 0..3 {
            self.active(closed)?;
            if self.requests >= 96 { return Err(invalid_response()); }
            self.requests += 1;
            let position = start + filled;
            let mut socket = TcpStream::connect_timeout(&self.address, CONNECT_TIMEOUT)?;
            socket.set_read_timeout(Some(POLL_TIMEOUT))?;
            socket.set_write_timeout(Some(POLL_TIMEOUT))?;
            write!(socket, "GET {} HTTP/1.1\r\nHost: {}\r\nRange: bytes={position}-{}\r\nConnection: close\r\n\r\n",
                   self.path, self.address, end - 1)?;
            let mut response = BufReader::new(socket);
            self.headers(&mut response, position, end, closed)?;
            while filled < block.len() {
                self.active(closed)?;
                match response.read(&mut block[filled..]) {
                    Ok(0) => break,
                    Ok(bytes) => filled += bytes,
                    Err(error) if matches!(error.kind(), io::ErrorKind::Interrupted |
                        io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock) => continue,
                    Err(error) if error.kind() == io::ErrorKind::ConnectionReset => break,
                    Err(error) => return Err(error),
                }
            }
            if filled == block.len() { return Ok(block); }
            // The origin authenticated the original byte extent in its range
            // response. Resume the same block at the first undelivered byte.
        }
        Err(io::ErrorKind::UnexpectedEof.into())
    }

    fn headers(&self, response: &mut impl BufRead, start: usize, end: usize, closed: &AtomicBool) -> io::Result<()> {
        let expected_range = format!("bytes {start}-{}/{}", end - 1, self.size);
        let mut budget = HEADER_LIMIT;
        let mut line = Vec::new();
        self.line(response, &mut line, &mut budget, closed)?;
        let mut status = line.split(|&b| b == b' ');
        if !matches!(status.next(), Some(b"HTTP/1.0" | b"HTTP/1.1")) || status.next() != Some(b"206") {
            return Err(invalid_response());
        }
        let mut length = None;
        let mut range = None;
        loop {
            line.clear();
            self.line(response, &mut line, &mut budget, closed)?;
            if line == b"\r\n" { break; }
            let field = std::str::from_utf8(&line).map_err(|_| invalid_response())?;
            let (key, value) = field.split_once(':').ok_or_else(invalid_response)?;
            if key.eq_ignore_ascii_case("Content-Length") {
                if length.is_some() { return Err(invalid_response()); }
                length = Some(value.trim().parse::<usize>().map_err(|_| invalid_response())?);
            } else if key.eq_ignore_ascii_case("Content-Range") {
                if range.is_some() { return Err(invalid_response()); }
                range = Some(value.trim() == expected_range);
            } else if key.eq_ignore_ascii_case("Transfer-Encoding") {
                return Err(invalid_response());
            }
        }
        if length == Some(end - start) && range == Some(true) { Ok(()) } else { Err(invalid_response()) }
    }

    fn line(&self, response: &mut impl BufRead, line: &mut Vec<u8>, budget: &mut usize,
            closed: &AtomicBool) -> io::Result<()> {
        while *budget > 0 {
            self.active(closed)?;
            let previous = line.len();
            let result = (&mut *response).take(*budget as u64).read_until(b'\n', line);
            *budget -= line.len() - previous;
            if line.ends_with(b"\r\n") { return Ok(()); }
            match result {
                Err(error) if matches!(error.kind(), io::ErrorKind::Interrupted |
                    io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock) => continue,
                _ => return Err(invalid_response()),
            }
        }
        Err(invalid_response())
    }

    fn active(&self, closed: &AtomicBool) -> io::Result<()> {
        if closed.load(Ordering::Acquire) { return Err(io::ErrorKind::Interrupted.into()); }
        if Instant::now() >= self.deadline { return Err(io::ErrorKind::TimedOut.into()); }
        Ok(())
    }
}

fn invalid_response() -> io::Error { io::ErrorKind::InvalidData.into() }

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    #[test]
    fn trailing_metadata_does_not_request_unpublished_video() {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        let offset = BLOCK + 4096;
        let origin = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            let request = BufReader::new(&socket).lines().map(Result::unwrap)
                .take_while(|line| !line.is_empty()).collect::<Vec<_>>();
            let range = format!("{offset}-{}", offset + 3);
            assert!(request.contains(&format!("Range: bytes={range}")));
            write!(socket, "HTTP/1.1 206 Partial Content\r\nContent-Length: 4\r\nContent-Range: bytes {range}/{}\r\n\r\nmoov", offset + 4).unwrap();
        });
        let url = format!("http://127.0.0.1:{port}/82d17bc4-8a79-4b23-83ab-7d654a123000.mp4");
        let mut reader = LoopbackReader::new(&url, offset + 4).unwrap();
        let mut bytes = [0; 4];
        reader.read_at(offset, &mut bytes, &AtomicBool::new(false)).unwrap();
        assert_eq!(&bytes, b"moov");
        assert_eq!(reader.available_at(offset as u64 - 1), 0);
        origin.join().unwrap();
    }

    #[test]
    fn resumes_truncated_input_at_the_first_missing_byte() {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        let origin = std::thread::spawn(move || {
            for (range, body) in [("0-7", "abcd"), ("4-7", "efgh")] {
                let (mut socket, _) = listener.accept().unwrap();
                socket.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
                let mut reader = BufReader::new(&socket);
                let mut request = String::new();
                loop {
                    let mut line = String::new();
                    assert!(reader.read_line(&mut line).unwrap() > 0);
                    if line == "\r\n" { break; }
                    request.push_str(&line);
                }
                assert!(request.contains(&format!("Range: bytes={range}\r\n")));
                let expected = if range == "0-7" { 8 } else { 4 };
                write!(socket, "HTTP/1.1 206 Partial Content\r\nContent-Length: {expected}\r\nContent-Range: bytes {range}/8\r\n\r\n{body}").unwrap();
            }
        });
        let url = format!("http://127.0.0.1:{port}/82d17bc4-8a79-4b23-83ab-7d654a123000.mp4");
        let mut reader = LoopbackReader::new(&url, 8).unwrap();
        let closed = AtomicBool::new(false);
        let mut bytes = [0; 5];
        assert_eq!(reader.read_at(2, &mut bytes, &closed).unwrap(), 5);
        assert_eq!(&bytes, b"cdefg");
        assert_eq!(reader.available_at(2), 6);
        assert_eq!(reader.available_at(8), 0);
        assert_eq!(reader.read_at(8, &mut bytes, &closed).unwrap(), 0);
        origin.join().unwrap();
        assert!(LoopbackReader::new(&url.replace("127.0.0.1", "192.168.1.1"), 8).is_none());
    }
}
