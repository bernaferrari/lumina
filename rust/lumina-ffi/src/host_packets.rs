use std::sync::mpsc::{SyncSender, TrySendError};

use lumina_core::protocol::VideoPacket;

pub(crate) struct HostPackets {
    sender: SyncSender<VideoPacket>,
    waiting_for_keyframe: bool,
}

impl HostPackets {
    pub fn new(sender: SyncSender<VideoPacket>) -> Self {
        Self {
            sender,
            waiting_for_keyframe: false,
        }
    }

    pub fn send(&mut self, packet: VideoPacket) -> Result<(), TrySendError<VideoPacket>> {
        // Overflow breaks the encoder's reference chain. Do not forward its
        // dependents just because the queue has space again. A keyframe must
        // actually enter the queue before interframes can follow it.
        if self.waiting_for_keyframe && !packet.keyframe {
            return Ok(());
        }
        match self.sender.try_send(packet) {
            Ok(()) => {
                self.waiting_for_keyframe = false;
                Ok(())
            }
            Err(error @ TrySendError::Full(_)) => {
                self.waiting_for_keyframe = true;
                Err(error)
            }
            Err(error) => Err(error),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc::sync_channel;

    fn packet(sequence: u64, keyframe: bool) -> VideoPacket {
        VideoPacket {
            timestamp_us: sequence,
            width: 16,
            height: 16,
            keyframe,
            encrypted: true,
            payload: vec![1],
        }
    }

    #[test]
    fn overflow_skips_dependents_until_a_keyframe_is_actually_queued() {
        let (sender, receiver) = sync_channel(1);
        let mut queue = HostPackets::new(sender);
        queue.send(packet(1, true)).unwrap();
        assert!(matches!(
            queue.send(packet(2, false)),
            Err(TrySendError::Full(_))
        ));
        // A keyframe that also hits the full queue cannot restore the chain.
        assert!(matches!(
            queue.send(packet(3, true)),
            Err(TrySendError::Full(_))
        ));
        assert_eq!(receiver.recv().unwrap().timestamp_us, 1);
        queue.send(packet(4, false)).unwrap();
        assert!(
            receiver.try_recv().is_err(),
            "dependent interframe must not reach viewer"
        );
        queue.send(packet(5, true)).unwrap();
        assert_eq!(receiver.recv().unwrap().timestamp_us, 5);
        queue.send(packet(6, false)).unwrap();
        assert_eq!(receiver.recv().unwrap().timestamp_us, 6);
        drop(receiver);
        assert!(matches!(
            queue.send(packet(7, false)),
            Err(TrySendError::Disconnected(_))
        ));
    }
}
