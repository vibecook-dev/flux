//! The first Colour sort opts a combined library into pixel sampling.
//! One worker per server, one decode at a time, no persistent task per
//! image. Round-robin libraries and yield to playback and interactive IO.
use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;

use flux_catalog::photos::{self, ColourSample};
use flux_core::api::Id;
use tokio::sync::{Mutex, Notify};
use tokio::task::spawn_blocking;

use super::{acquire, read_input, AppState, REQUEST_LIMIT};

#[derive(Default)]
pub(super) struct Queue {
    libraries: Mutex<BTreeMap<Id, Id>>,
    ready: Notify,
}

impl Queue {
    pub(super) async fn request(&self, library: Id) {
        self.libraries.lock().await.entry(library).or_default();
        self.ready.notify_one();
    }

    async fn next(&self, last: Id) -> (Id, Id) {
        loop {
            {
                let libs = self.libraries.lock().await;
                if let Some((&id, &after)) = libs
                    .range(last.saturating_add(1)..)
                    .next()
                    .or_else(|| libs.first_key_value())
                {
                    return (id, after);
                }
            }
            self.ready.notified().await;
        }
    }
}

async fn sample(st: &AppState, id: Id, after: Id) -> flux_catalog::Result<Option<Id>> {
    let sources = st
        .catalog
        .read(move |c| photos::colour_batch(c, id, after))
        .await?;
    let mut samples = Vec::new();
    let mut last = None;
    for source in sources {
        while st.activity.media_idle_ms() < 5000 || st.photos.requests.available_permits() < REQUEST_LIMIT {
            tokio::select! {
                _=st.shutdown.cancelled()=>return Ok(None),
                _=tokio::time::sleep(Duration::from_millis(250))=>{}
            }
        }
        if st.shutdown.is_cancelled() {
            return Ok(None);
        }
        let n = if source.file.size > 8 * 1024 * 1024 || source.pixels > 24_000_000 {
            st.photos.concurrency
        } else if source.pixels > 16_000_000 {
            st.photos.concurrency.div_ceil(2)
        } else {
            1
        };
        let Ok(read) = acquire(&st.photos.reads, 1).await else {
            return Ok(None);
        };
        let Ok(decode) = acquire(&st.photos.decodes, n).await else {
            return Ok(None);
        };
        last = Some(source.id);
        if let Ok(Some(sample)) = spawn_blocking(move || {
            let _permits = (read, decode);
            let input = read_input(&source).ok()?;
            let rgb = flux_photo::average_rgb(&input.bytes);
            Some(ColourSample { id: source.id, rgb })
        })
        .await
        {
            samples.push(sample);
        }
    }
    if !samples.is_empty() {
        st.catalog.writer().save_colours(samples).await?;
    }
    Ok(last)
}

pub(crate) fn colour_worker(st: Arc<AppState>) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let queue = &st.photos.colours;
        let mut previous = 0;
        loop {
            let (id, after) = tokio::select! {
                _=st.shutdown.cancelled()=>return,
                next=queue.next(previous)=>next,
            };
            previous = id;
            match sample(&st, id, after).await {
                Ok(Some(last)) => {
                    queue.libraries.lock().await.insert(id, last);
                }
                result => {
                    if let Err(e) = result {
                        tracing::warn!(library_id=id,error=%e,"could not save photo colours");
                    }
                    queue.libraries.lock().await.remove(&id);
                }
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
}
