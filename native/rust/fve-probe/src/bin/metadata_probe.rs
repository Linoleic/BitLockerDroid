mod common;
use fve_probe::{parse, Error};
fn main() -> std::io::Result<()> {
    match parse(&common::fixture()?) {
        // The synthetic generator stores the copy number in next_counter.
        Ok(m) => println!(
            concat!(
                r#"{{"result":"DIS_RET_SUCCESS","sector_size":{},"algorithm":{},"#,
                r#""volume_size":{},"metadata_size":{},"version":{},"copy":{}}}"#
            ),
            m.sector_size, m.algorithm, m.volume_size, m.metadata_size, m.version, m.next_counter
        ),
        Err(e) => {
            let name = match e {
                Error::HeaderRead => "VOLUME_HEADER_READ",
                Error::HeaderCheck => "VOLUME_HEADER_CHECK",
                Error::MetadataOffset => "METADATA_OFFSET",
                Error::MetadataCheck => "METADATA_CHECK",
                Error::Version => "METADATA_VERSION_UNSUPPORTED",
                Error::State => "VOLUME_STATE_NOT_SAFE",
                Error::Dataset => "DATASET_CHECK",
                Error::Algorithm => "CRYPTO_ALGORITHM_UNSUPPORTED",
            };
            println!(r#"{{"result":"DIS_RET_ERROR_{name}"}}"#);
        }
    }
    Ok(())
}
