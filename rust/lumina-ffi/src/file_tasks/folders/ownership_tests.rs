use super::*;

#[tokio::test]
async fn cancelling_actual_join_waiter_returns_pending_worker_for_a_later_join() {
    let release = Arc::new(tokio::sync::Notify::new());
    let witness = Arc::new(AtomicBool::new(false));
    let worker_release = release.clone();
    let worker_witness = witness.clone();
    let slot = Arc::new(Mutex::new(Some(tokio::spawn(async move {
        worker_release.notified().await;
        worker_witness.store(true, Ordering::Release);
    }))));
    let borrowed = Arc::new(tokio::sync::Notify::new());
    let waiter_slot = slot.clone();
    let waiter_borrowed = borrowed.clone();
    let mut waiter = tokio::spawn(async move {
        let mut owned = PendingFolderJoin::take(&waiter_slot).unwrap();
        waiter_borrowed.notify_one();
        owned.handle.as_mut().unwrap().await.unwrap();
        owned.handle.take();
    });
    tokio::time::timeout(Duration::from_secs(2), borrowed.notified())
        .await
        .unwrap();
    waiter.abort();
    assert!(
        tokio::time::timeout(Duration::from_secs(2), &mut waiter)
            .await
            .unwrap()
            .unwrap_err()
            .is_cancelled()
    );
    assert!(!witness.load(Ordering::Acquire));
    let mut returned = PendingFolderJoin::take(&slot)
        .expect("cancelling a waiter must retain the actual owned worker");
    release.notify_one();
    tokio::time::timeout(Duration::from_secs(2), returned.handle.as_mut().unwrap())
        .await
        .unwrap()
        .unwrap();
    returned.handle.take();
    assert!(witness.load(Ordering::Acquire));
    assert!(slot.lock().is_none());
}
