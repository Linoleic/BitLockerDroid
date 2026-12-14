mod common;
use fve_probe::{header, Error};
fn main() -> std::io::Result<()> {
    match header(&common::fixture()?) {
        Ok(h) => println!(
            r#"{{"result":"ok","sector_size":{},"regions":{:?}}}"#,
            h.sector_size, h.regions
        ),
        Err(e) => {
            let name = match e {
                Error::HeaderRead => "header_read",
                Error::HeaderCheck => "header_check",
                Error::MetadataOffset => "metadata_offset",
                _ => return Err(std::io::ErrorKind::InvalidData.into()),
            };
            println!(r#"{{"result":"{name}"}}"#);
        }
    }
    Ok(())
}
