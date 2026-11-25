//! Owned Gliff session with independent video and command processing.
use crate::{Client, Event, bridge::Bridge, ssh};
use gliff_proto::ClientMsg;
use std::sync::Mutex;
use std::thread::{self, JoinHandle};
use std::time::Duration;
use tokio::sync::{mpsc as async_mpsc, oneshot};

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error(transparent)]
    Ssh(#[from] ssh::Error),
    #[error(transparent)]
    Io(#[from] std::io::Error),
    #[error(transparent)]
    Protocol(#[from] crate::Error),
    #[error("Gliff connection timed out")]
    Timeout,
    #[error("Gliff session closed")]
    Closed,
    #[error("Gliff input queue is full")]
    Busy,
}

#[derive(Debug)]
pub enum SessionEvent {
    Message(Event),
    Failed(String),
}

pub struct Session {
    commands: async_mpsc::Sender<Command>,
    events: Mutex<async_mpsc::Receiver<SessionEvent>>,
    stop: Option<oneshot::Sender<()>>,
    worker: Option<JoinHandle<()>>,
}

struct Command {
    message: ClientMsg,
    payload: Option<Vec<u8>>,
}

impl Session {
    /// Connect synchronously on a background caller thread; the returned
    /// session owns the SSH channel, runtime and workers until it is dropped.
    pub fn open(config: &ssh::Config<'_>, width: u32, height: u32) -> Result<Self, Error> {
        let channel = ssh::Channel::connect(config)?;
        let (socket, bridge) = Bridge::open(channel)?;
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()?;
        let client = runtime.block_on(async {
            let stream = tokio::net::TcpStream::from_std(socket)?;
            let (reader, writer) = stream.into_split();
            tokio::time::timeout(
                Duration::from_secs(20),
                Client::connect(reader, writer, width, height),
            )
            .await
            .map_err(|_| Error::Timeout)?
            .map_err(Error::from)
        })?;
        let (commands, mut command_rx) = async_mpsc::channel::<Command>(128);
        let (event_tx, events) = async_mpsc::channel::<SessionEvent>(8);
        let (stop, stop_rx) = oneshot::channel();
        let worker = thread::Builder::new()
            .name("gliff-session".into())
            .spawn(move || {
                let _bridge = bridge;
                runtime.block_on(async move {
                    let mut client = client;
                    let sender = client.sender();
                    let reader_events = event_tx.clone();
                    let mut reader = tokio::spawn(async move {
                        loop {
                            match client.next().await {
                                Ok(event) => {
                                    if reader_events
                                        .send(SessionEvent::Message(event))
                                        .await
                                        .is_err()
                                    {
                                        break;
                                    }
                                }
                                Err(error) => {
                                    let _ = reader_events
                                        .send(SessionEvent::Failed(error.to_string()))
                                        .await;
                                    break;
                                }
                            }
                        }
                    });
                    let mut writer = tokio::spawn(async move {
                        while let Some(command) = command_rx.recv().await {
                            let result = match command.payload {
                                Some(payload) => {
                                    sender.send_payload(&command.message, &payload).await
                                }
                                None => sender.send(&command.message).await,
                            };
                            if let Err(error) = result {
                                let _ =
                                    event_tx.send(SessionEvent::Failed(error.to_string())).await;
                                break;
                            }
                        }
                    });
                    tokio::pin!(stop_rx);
                    tokio::select! {
                        _ = &mut stop_rx => (),
                        _ = &mut reader => (),
                        _ = &mut writer => (),
                    }
                    reader.abort();
                    writer.abort();
                });
            })?;
        Ok(Self {
            commands,
            events: Mutex::new(events),
            stop: Some(stop),
            worker: Some(worker),
        })
    }

    pub fn send(&self, message: ClientMsg) -> Result<(), Error> {
        self.send_command(Command {
            message,
            payload: None,
        })
    }

    pub fn send_payload(&self, message: ClientMsg, payload: Vec<u8>) -> Result<(), Error> {
        self.send_command(Command {
            message,
            payload: Some(payload),
        })
    }

    fn send_command(&self, command: Command) -> Result<(), Error> {
        self.commands
            .try_send(command)
            .map_err(|error| match error {
                async_mpsc::error::TrySendError::Full(_) => Error::Busy,
                async_mpsc::error::TrySendError::Closed(_) => Error::Closed,
            })
    }

    pub fn poll(&self) -> Result<Option<SessionEvent>, Error> {
        match self.events.lock().map_err(|_| Error::Closed)?.try_recv() {
            Ok(event) => Ok(Some(event)),
            Err(async_mpsc::error::TryRecvError::Empty) => Ok(None),
            Err(async_mpsc::error::TryRecvError::Disconnected) => Err(Error::Closed),
        }
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        if let Some(stop) = self.stop.take() {
            let _ = stop.send(());
        }
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    };

    #[test]
    fn send_reports_busy_when_queue_full_and_closed_when_receiver_dropped() {
        let (commands, mut command_rx) = async_mpsc::channel::<Command>(1);
        let (_event_tx, events) = async_mpsc::channel::<SessionEvent>(1);
        let session = Session {
            commands,
            events: Mutex::new(events),
            stop: None,
            worker: None,
        };

        session.send(ClientMsg::RequestKeyframe).unwrap();
        assert!(matches!(
            session.send(ClientMsg::RequestKeyframe),
            Err(Error::Busy)
        ));
        assert!(matches!(
            session.send_payload(
                ClientMsg::ClipboardData {
                    id: 1,
                    offset: 0,
                    data_len: 3,
                    done: true,
                },
                vec![1, 2, 3],
            ),
            Err(Error::Busy)
        ));

        let queued = command_rx.try_recv().unwrap();
        assert!(queued.payload.is_none());
        session
            .send_payload(
                ClientMsg::ClipboardData {
                    id: 2,
                    offset: 0,
                    data_len: 2,
                    done: true,
                },
                vec![9, 8],
            )
            .unwrap();
        let with_payload = command_rx.try_recv().unwrap();
        assert_eq!(with_payload.payload.as_deref(), Some([9, 8].as_slice()));

        drop(command_rx);
        assert!(matches!(
            session.send(ClientMsg::RequestKeyframe),
            Err(Error::Closed)
        ));
    }

    #[test]
    fn poll_handles_empty_queued_and_closed_channels() {
        let (commands, _command_rx) = async_mpsc::channel::<Command>(1);
        let (event_tx, events) = async_mpsc::channel::<SessionEvent>(2);
        let session = Session {
            commands,
            events: Mutex::new(events),
            stop: None,
            worker: None,
        };

        assert!(session.poll().unwrap().is_none());
        event_tx
            .try_send(SessionEvent::Failed("disconnected".into()))
            .unwrap();
        match session.poll().unwrap() {
            Some(SessionEvent::Failed(message)) => assert_eq!(message, "disconnected"),
            other => panic!("expected Failed event, got {other:?}"),
        }
        assert!(session.poll().unwrap().is_none());

        drop(event_tx);
        assert!(matches!(session.poll(), Err(Error::Closed)));
    }

    #[test]
    fn drop_signals_stop_and_joins_worker_thread() {
        let (commands, _command_rx) = async_mpsc::channel::<Command>(1);
        let (_event_tx, events) = async_mpsc::channel::<SessionEvent>(1);
        let (stop, stop_rx) = oneshot::channel();
        let stopped = Arc::new(AtomicBool::new(false));
        let flag = Arc::clone(&stopped);
        let worker = thread::spawn(move || {
            let _ = stop_rx.blocking_recv();
            flag.store(true, Ordering::Release);
        });
        let session = Session {
            commands,
            events: Mutex::new(events),
            stop: Some(stop),
            worker: Some(worker),
        };
        drop(session);
        assert!(stopped.load(Ordering::Acquire));
    }

    #[test]
    fn open_propagates_ssh_error_when_port_is_closed() {
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);

        let err = Session::open(
            &ssh::Config {
                host: "127.0.0.1",
                port,
                username: "tester",
                password: "pw",
                host_key_sha256: [0; 32],
                host_key_algorithm: ssh::HostKeyAlgorithm::Ed25519,
            },
            1280,
            720,
        )
        .err()
        .expect("closed SSH port must fail Session::open");
        assert!(matches!(err, Error::Ssh(ssh::Error::Network(_))));
    }
}
