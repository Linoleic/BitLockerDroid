use std::{
    env,
    fs::File,
    io::{self, Read},
};

pub fn fixture() -> io::Result<Vec<u8>> {
    const LIMIT: u64 = 4 * 1024 * 1024;
    let path = env::args_os().nth(1).ok_or(io::ErrorKind::InvalidInput)?;
    let mut data = Vec::new();
    File::open(path)?.take(LIMIT + 1).read_to_end(&mut data)?;
    if data.len() as u64 > LIMIT {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(data)
}
