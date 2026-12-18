//! Synchronous copy from already admitted native body storage. Cursor changes
//! only after the destination confirms the complete copy. No JVM pinning,
//! network access, allocation or additional scratch ownership in this helper.
#[derive(Debug, Eq, PartialEq)]
pub(crate) enum DeliveryError<E> {
    Extent,
    Destination(E),
}

pub(crate) fn deliver_pending<E>(
    pending: &[u8],
    offset: &mut usize,
    maximum: usize,
    deliver: impl FnOnce(&[u8]) -> Result<(), E>,
) -> Result<usize, DeliveryError<E>> {
    let available = pending.get(*offset..).ok_or(DeliveryError::Extent)?;
    let count = maximum.min(available.len());
    if count == 0 {
        return Err(DeliveryError::Extent);
    }
    deliver(&available[..count]).map_err(DeliveryError::Destination)?;
    *offset += count;
    Ok(count)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_borrowed_bytes_and_partial_reads() {
        let pending = [1, 2, 3, 4, 5];
        let mut offset = 0;
        let mut output = [0; 5];
        assert_eq!(
            deliver_pending(&pending, &mut offset, 3, |bytes| {
                // Same backing, not a newly allocated intermediate buffer.
                assert_eq!(bytes.as_ptr(), pending.as_ptr());
                output[..3].copy_from_slice(bytes);
                Ok::<_, ()>(())
            }),
            Ok(3)
        );
        assert_eq!(
            deliver_pending(&pending, &mut offset, 4, |bytes| {
                assert_eq!(bytes.as_ptr(), pending[3..].as_ptr());
                output[3..].copy_from_slice(bytes);
                Ok::<_, ()>(())
            }),
            Ok(2)
        );
        assert_eq!(offset, 5);
        assert_eq!(output, pending);
    }

    #[test]
    fn failed_copy_and_invalid_extent_do_not_advance_cursor() {
        let pending = [1, 2, 3];
        let mut offset = 1;
        assert_eq!(
            deliver_pending(&pending, &mut offset, 3, |_| Err(7)),
            Err(DeliveryError::Destination(7))
        );
        assert_eq!(offset, 1);
        assert_eq!(
            deliver_pending(&pending, &mut offset, 0, |_| Ok::<_, ()>(())),
            Err(DeliveryError::Extent)
        );
        assert_eq!(offset, 1);
        offset = 4;
        assert_eq!(
            deliver_pending(&pending, &mut offset, 2, |_| Ok::<_, ()>(())),
            Err(DeliveryError::Extent)
        );
        assert_eq!(offset, 4);
    }
}
