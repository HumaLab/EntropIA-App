//! R6 S6a numbering under stress: concurrent creates stay unique per
//! type, deletes never free a number, both app languages number, and a
//! supplied title consumes no number.

use std::path::PathBuf;
use std::sync::Arc;

use entropia_app_lib::store::Store;

struct Ctx {
    _base: PathBuf,
    store: Store,
}

impl Ctx {
    fn memory(tag: &str) -> Self {
        let base = std::env::temp_dir().join(format!(
            "entropia-numbered-test-{}-{}-{}",
            std::process::id(),
            tag,
            uuid::Uuid::new_v4()
        ));
        let files_dir = base.join("files");
        std::fs::create_dir_all(&files_dir).unwrap();
        let store = Store::open_in_memory(&files_dir).unwrap();
        Ctx { _base: base, store }
    }
}

impl Drop for Ctx {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self._base);
    }
}

fn title_of(store: &Store, id: &str) -> String {
    store
        .get_item(id)
        .unwrap()
        .metadata
        .get("title")
        .and_then(|t| t.as_str())
        .unwrap_or_default()
        .to_string()
}

#[test]
fn concurrent_creates_number_uniquely_and_deletes_never_reuse() {
    // Own temp dir (Arc-shared store; removed at the end of the test).
    let base = std::env::temp_dir().join(format!(
        "entropia-numbered-test-{}-concurrent-{}",
        std::process::id(),
        uuid::Uuid::new_v4()
    ));
    std::fs::create_dir_all(base.join("files")).unwrap();
    let store = Arc::new(Store::open_in_memory(&base.join("files")).unwrap());
    let batch = store.create_batch("Caja 1").unwrap().id;
    let at = "2026-11-24T10:00:00-03:00";

    // 8 threads x 25 creates: the same-transaction counter must assign
    // 200 distinct numbers, exactly 00001..00200.
    let per_thread: Vec<Vec<String>> = std::thread::scope(|s| {
        (0..8)
            .map(|_| {
                s.spawn(|| {
                    (0..25)
                        .map(|_| {
                            store
                                .create_item(&batch, "document", at, "{}", None, None)
                                .unwrap()
                                .metadata
                                .get("title")
                                .and_then(|t| t.as_str())
                                .unwrap_or_default()
                                .to_string()
                        })
                        .collect::<Vec<_>>()
                })
            })
            .collect::<Vec<_>>()
            .into_iter()
            .map(|h| h.join().unwrap())
            .collect()
    });
    let mut titles: Vec<String> = per_thread.into_iter().flatten().collect();
    assert_eq!(titles.len(), 200);
    titles.sort();
    titles.dedup();
    assert_eq!(titles.len(), 200, "every concurrent create takes its own number");
    let expected: Vec<String> = (1..=200).map(|n| format!("Documento {n:05}")).collect();
    assert_eq!(titles, expected);

    // Deleting frees nothing: the next numbers continue past the peak.
    let victims: Vec<String> = store
        .list_items(&batch)
        .unwrap()
        .into_iter()
        .take(3)
        .map(|item| item.id)
        .collect();
    assert_eq!(victims.len(), 3);
    for id in &victims {
        store.delete_item(id).unwrap();
    }
    let mut continued = Vec::new();
    for _ in 0..3 {
        let item = store.create_item(&batch, "document", at, "{}", None, None).unwrap();
        continued.push(title_of(&store, &item.id));
    }
    assert_eq!(continued, vec!["Documento 00201", "Documento 00202", "Documento 00203"]);
    drop(store);
    let _ = std::fs::remove_dir_all(&base);
}

#[test]
fn numbering_uses_the_app_language_per_type() {
    let ctx = Ctx::memory("lang");
    let batch = ctx.store.create_batch("Box 1").unwrap().id;
    let at = "2026-11-24T10:00:00-03:00";
    ctx.store.set_setting("language", "en").unwrap();
    for (kind, expected) in [
        ("document", "Document 00001"),
        ("photo", "Photo 00001"),
        ("interview", "Interview 00001"),
    ] {
        let item = ctx.store.create_item(&batch, kind, at, "{}", None, None).unwrap();
        assert_eq!(title_of(&ctx.store, &item.id), expected);
    }
    // Untouched counters in Spanish keep their own series.
    ctx.store.set_setting("language", "es").unwrap();
    let doc = ctx.store.create_item(&batch, "document", at, "{}", None, None).unwrap();
    assert_eq!(title_of(&ctx.store, &doc.id), "Documento 00002");
}

#[test]
fn supplied_title_consumes_no_number() {
    let ctx = Ctx::memory("explicit");
    let batch = ctx.store.create_batch("Caja 1").unwrap().id;
    let at = "2026-11-24T10:00:00-03:00";
    let first = ctx.store.create_item(&batch, "photo", at, "{}", None, None).unwrap();
    assert_eq!(title_of(&ctx.store, &first.id), "Foto 00001");
    let named = ctx
        .store
        .create_item(&batch, "photo", at, r#"{"title":"Muelle"}"#, None, None)
        .unwrap();
    assert_eq!(title_of(&ctx.store, &named.id), "Muelle");
    let second = ctx.store.create_item(&batch, "photo", at, "{}", None, None).unwrap();
    assert_eq!(title_of(&ctx.store, &second.id), "Foto 00002");
}
