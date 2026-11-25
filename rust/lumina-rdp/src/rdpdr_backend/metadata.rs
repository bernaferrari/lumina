//! Windows FILETIME, FileAttributes, and RDPDR directory entry info conversion.

use std::fs;
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

use ironrdp::rdpdr::pdu::efs::{
    FileAttributes, FileBothDirectoryInformation, FileDirectoryInformation,
    FileFullDirectoryInformation, FileInformationClass, FileInformationClassLevel,
    FileNamesInformation,
};

pub(super) const WINDOWS_EPOCH_OFFSET_SECS: i64 = 11_644_473_600;
pub(super) const BYTES_PER_SECTOR: u32 = 512;
pub(super) const SECTORS_PER_ALLOC: u32 = 8;
pub(super) const BYTES_PER_ALLOC: u64 = 4096;

pub(super) fn directory_info_from_entry(
    name: &str,
    metadata: Option<&fs::Metadata>,
    class: FileInformationClassLevel,
) -> Option<FileInformationClass> {
    let (creation, accessed, modified, size, attributes) = if let Some(metadata) = metadata {
        (
            system_time_to_filetime(metadata.created().ok()),
            system_time_to_filetime(metadata.accessed().ok()),
            system_time_to_filetime(metadata.modified().ok()),
            metadata.len() as i64,
            file_attributes_from_metadata(metadata),
        )
    } else {
        (0, 0, 0, 0, FileAttributes::FILE_ATTRIBUTE_DIRECTORY)
    };

    match class {
        FileInformationClassLevel::FILE_BOTH_DIRECTORY_INFORMATION => Some(
            FileInformationClass::BothDirectory(FileBothDirectoryInformation::new(
                creation,
                accessed,
                modified,
                modified,
                size,
                attributes,
                name.to_owned(),
            )),
        ),
        FileInformationClassLevel::FILE_FULL_DIRECTORY_INFORMATION => Some(
            FileInformationClass::FullDirectory(FileFullDirectoryInformation::new(
                creation,
                accessed,
                modified,
                modified,
                size,
                attributes,
                name.to_owned(),
            )),
        ),
        FileInformationClassLevel::FILE_DIRECTORY_INFORMATION => Some(
            FileInformationClass::Directory(FileDirectoryInformation::new(
                creation,
                accessed,
                modified,
                modified,
                size,
                attributes,
                name.to_owned(),
            )),
        ),
        FileInformationClassLevel::FILE_NAMES_INFORMATION => Some(FileInformationClass::Names(
            FileNamesInformation::new(name.to_owned()),
        )),
        _ => None,
    }
}

pub(super) fn file_attributes_from_metadata(metadata: &fs::Metadata) -> FileAttributes {
    let mut attrs = if metadata.is_dir() {
        FileAttributes::FILE_ATTRIBUTE_DIRECTORY
    } else {
        FileAttributes::FILE_ATTRIBUTE_NORMAL
    };
    if metadata.permissions().readonly() {
        attrs |= FileAttributes::FILE_ATTRIBUTE_READONLY;
    }
    attrs
}

pub(super) fn system_time_to_filetime(time: Option<SystemTime>) -> i64 {
    let duration = time
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .unwrap_or_default();
    let secs = duration.as_secs() as i64;
    let nanos = duration.subsec_nanos() as i64;
    (secs + WINDOWS_EPOCH_OFFSET_SECS) * 10_000_000 + nanos / 100
}

pub(super) fn disk_space_bytes(_path: &Path) -> Option<(u64, u64)> {
    None
}
