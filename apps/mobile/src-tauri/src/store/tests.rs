//! Behavior tests for the T1 local data model (RED first, then GREEN).
//! SQLite runs in memory; captured/zipped bytes live in a temp dir that the
//! fixture removes on drop.

use super::logic::{ConsentUpdate, Store};
use super::models::expected_receipt;

struct Fixture {
    _tmp: std::path::PathBuf,
    files_dir: std::path::PathBuf,
    store: Store,
}

impl Fixture {
    fn new() -> Self {
        let base = std::env::temp_dir().join(format!(
            "entropia-store-test-{}-{}",
            std::process::id(),
            uuid::Uuid::new_v4()
        ));
        let files_dir = base.join("files");
        std::fs::create_dir_all(&files_dir).unwrap();
        let store = Store::open_in_memory(&files_dir).unwrap();
        Fixture {
            _tmp: base,
            files_dir,
            store,
        }
    }

    /// Writes bytes under the files dir; returns the absolute path string.
    fn capture(&self, name: &str, bytes: &[u8]) -> String {
        let path = self.files_dir.join(name);
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).unwrap();
        }
        std::fs::write(&path, bytes).unwrap();
        path.to_string_lossy().to_string()
    }

    fn batch(&self, name: &str) -> String {
        self.store.create_batch(name).unwrap().id
    }

    fn doc(&self, batch_id: &str) -> String {
        self.store
            .create_item(
                batch_id,
                "document",
                "2026-11-23T10:20:00-03:00",
                r#"{"title":"Carta de 1923"}"#,
                None,
                None,
            )
            .unwrap()
            .id
    }

    fn interview(&self, batch_id: &str) -> String {
        self.store
            .create_item(
                batch_id,
                "interview",
                "2026-11-23T11:05:00-03:00",
                r#"{"title":"Entrevista a J. G.","language":"es"}"#,
                Some(r#"[{"name":"Ana","role":"interviewer"}]"#),
                None,
            )
            .unwrap()
            .id
    }

    fn consent_grant(&self, item_id: &str, end_ms: i64) {
        self.store
            .set_consent(
                item_id,
                ConsentUpdate {
                    status: Some("granted".to_string()),
                    end_ms: Some(end_ms),
                    formula: Some(
                        "Soy Ana, del proyecto Puerto. ¿Aceptás que grabe esta entrevista?"
                            .to_string(),
                    ),
                    ..Default::default()
                },
            )
            .unwrap();
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self._tmp);
    }
}

#[test]
fn migrations_create_schema_and_seed_settings() {
    let f = Fixture::new();
    assert_eq!(f.store.get_setting("language").unwrap().as_deref(), Some("es"));
    assert_eq!(
        f.store.get_setting("gps.enabled").unwrap().as_deref(),
        Some("false")
    );
    assert_eq!(
        f.store
            .get_setting("consent.formula_version")
            .unwrap()
            .as_deref(),
        Some("1")
    );
    // Batch round-trip proves the tables exist.
    let b = f.store.create_batch("Archivo General, caja 12").unwrap();
    assert_eq!(b.renamed_at, None);
    assert!(f.store.list_batches().unwrap().len() == 1);
}

#[test]
fn item_starts_at_revision_one() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let item = f.doc(&batch);
    assert_eq!(f.store.get_item(&item).unwrap().revision, 1);
}

#[test]
fn revision_bumps_on_every_kind_of_change() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let photo_a = f.capture("a.jpg", &[1, 2, 3]);

    // Ficha.
    let d = f
        .store
        .update_ficha(&doc, Some(r#"{"title":"Carta, rev 2"}"#), None, None)
        .unwrap();
    assert_eq!(d.revision, 2);
    // Add page (registers its original in the same op: still a single bump).
    let p1 = f.store.add_page(&doc, &photo_a).unwrap();
    assert_eq!(f.store.get_item(&doc).unwrap().revision, 3);
    let photo_b = f.capture("b.jpg", &[4, 5, 6]);
    f.store.add_page(&doc, &photo_b).unwrap();
    assert_eq!(f.store.get_item(&doc).unwrap().revision, 4);
    // Edited version for a page.
    let edited = f.capture("a-edited.jpg", &[7, 8]);
    f.store.add_edited(&p1.page_id, &edited, None).unwrap();
    assert_eq!(f.store.get_item(&doc).unwrap().revision, 5);
    // Reorder.
    let pages = f.store.get_item(&doc).unwrap().pages;
    let reversed: Vec<String> = pages.iter().rev().map(|p| p.page_id.clone()).collect();
    f.store.reorder_pages(&doc, reversed).unwrap();
    assert_eq!(f.store.get_item(&doc).unwrap().revision, 6);
    // Delete page.
    f.store.delete_page(&p1.page_id).unwrap();
    assert_eq!(f.store.get_item(&doc).unwrap().revision, 7);

    // Interview side: consent and markers bump too.
    let iv = f.interview(&batch);
    let audio = f.capture("iv.aac", &[9; 64]);
    f.store
        .register_file(&iv, None, "audio", &audio, Some(100_000))
        .unwrap();
    assert_eq!(f.store.get_item(&iv).unwrap().revision, 2);
    f.consent_grant(&iv, 48_200);
    assert_eq!(f.store.get_item(&iv).unwrap().revision, 3);
    f.store.add_marker(&iv, 612_000 % 100_000, "habla del puerto").unwrap();
    assert_eq!(f.store.get_item(&iv).unwrap().revision, 4);
}

#[test]
fn original_is_untouched_by_edited_version() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let orig = f.capture("p.jpg", &[1, 2, 3, 4]);
    let page = f.store.add_page(&doc, &orig).unwrap();
    let before = page.files.iter().find(|x| x.role == "original").unwrap().clone();
    let ed = f.capture("p-edited.jpg", &[5, 6]);
    f.store.add_edited(&page.page_id, &ed, None).unwrap();
    let after = f.store.get_item(&doc).unwrap();
    let page_after = after.pages.iter().find(|p| p.page_id == page.page_id).unwrap();
    let orig_after = page_after.files.iter().find(|x| x.role == "original").unwrap();
    assert_eq!(orig_after.sha256, before.sha256);
    assert_eq!(orig_after.rel_path, before.rel_path);
    assert_eq!(orig_after.bytes, before.bytes);
    assert_eq!(page_after.files.len(), 2);
}

#[test]
fn audio_is_unique_and_has_no_update_path() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let a1 = f.capture("one.aac", &[1; 32]);
    let first = f.store.register_file(&iv, None, "audio", &a1, Some(10_000)).unwrap();
    let a2 = f.capture("two.aac", &[2; 32]);
    assert!(f
        .store
        .register_file(&iv, None, "audio", &a2, Some(10_000))
        .is_err());
    let detail = f.store.get_item(&iv).unwrap();
    assert_eq!(detail.files.len(), 1);
    assert_eq!(detail.files[0].sha256, first.sha256);
}

#[test]
fn reorder_keeps_positions_dense() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let mut ids = Vec::new();
    for i in 0..3 {
        let p = f.capture(&format!("p{i}.jpg"), &[i]);
        ids.push(f.store.add_page(&doc, &p).unwrap().page_id);
    }
    let reversed: Vec<String> = ids.iter().rev().cloned().collect();
    let pages = f.store.reorder_pages(&doc, reversed.clone()).unwrap();
    assert_eq!(
        pages.iter().map(|p| p.page_id.clone()).collect::<Vec<_>>(),
        reversed
    );
    assert_eq!(
        pages.iter().map(|p| p.position).collect::<Vec<_>>(),
        vec![0, 1, 2]
    );
    // Delete the middle page: positions stay dense.
    f.store.delete_page(&reversed[1]).unwrap();
    let rest = f.store.get_item(&doc).unwrap().pages;
    assert_eq!(rest.len(), 2);
    assert_eq!(
        rest.iter().map(|p| p.position).collect::<Vec<_>>(),
        vec![0, 1]
    );
    // Reorder with a wrong set fails and changes nothing.
    assert!(f.store.reorder_pages(&doc, vec![rest[0].page_id.clone()]).is_err());
    let unchanged = f.store.get_item(&doc).unwrap().pages;
    assert_eq!(unchanged.len(), 2);
}

#[test]
fn consent_pending_granted_denied_flow() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let audio = f.capture("iv.aac", &[3; 128]);
    f.store.register_file(&iv, None, "audio", &audio, Some(100_000)).unwrap();

    // pending is not exportable.
    assert!(!f.store.get_item(&iv).unwrap().exportable);
    // Grant needs an end bound inside the audio.
    assert!(f
        .store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("granted".to_string()),
                ..Default::default()
            }
        )
        .is_err());
    assert!(f
        .store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("granted".to_string()),
                end_ms: Some(200_000),
                ..Default::default()
            }
        )
        .is_err());
    f.consent_grant(&iv, 48_200);
    let c = f.store.get_item(&iv).unwrap().consent.unwrap();
    assert_eq!(c.status, "granted");
    assert!(f.store.get_item(&iv).unwrap().exportable);

    // granted -> pending without a recovered duration is rejected.
    assert!(f
        .store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("pending".to_string()),
                clear_end_ms: true,
                ..Default::default()
            }
        )
        .is_err());
    // A cut that kept the consent segment cannot downgrade either.
    assert!(f
        .store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("pending".to_string()),
                clear_end_ms: true,
                recovered_duration_ms: Some(90_000),
                ..Default::default()
            }
        )
        .is_err());
    // A cut that took the segment (end_ms beyond recovered audio) reopens it.
    f.store.add_marker(&iv, 80_000, "late note").unwrap();
    f.store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("pending".to_string()),
                clear_end_ms: true,
                recovered_duration_ms: Some(30_000),
                ..Default::default()
            }
        )
        .unwrap();
    let back = f.store.get_item(&iv).unwrap();
    let c2 = back.consent.unwrap();
    assert_eq!(c2.status, "pending");
    assert_eq!(c2.end_ms, None);
    assert!(!back.exportable);
    // Markers past the recovered audio were pruned with notice (gone).
    assert!(back.markers.iter().all(|m| m.ms <= 30_000));
}

#[test]
fn consent_marked_later_requires_listening_and_author() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let audio = f.capture("iv.aac", &[4; 64]);
    f.store.register_file(&iv, None, "audio", &audio, Some(60_000)).unwrap();

    let late = |listened: Option<bool>, by: Option<&str>| ConsentUpdate {
        status: Some("granted".to_string()),
        end_ms: Some(20_000),
        marked_later: Some(true),
        marked_by: by.map(|s| s.to_string()),
        formula: Some("Fórmula leída en la grabación.".to_string()),
        listened_fully: listened,
        ..Default::default()
    };
    assert!(f.store.set_consent(&iv, late(Some(false), Some("Ana"))).is_err());
    assert!(f.store.set_consent(&iv, late(Some(true), None)).is_err());
    assert!(f.store.set_consent(&iv, late(None, Some("Ana"))).is_err());
    f.store.set_consent(&iv, late(Some(true), Some("Ana"))).unwrap();
    let c = f.store.get_item(&iv).unwrap().consent.unwrap();
    assert!(c.marked_later);
    assert_eq!(c.marked_by.as_deref(), Some("Ana"));
    assert!(c.marked_at.is_some());
}

#[test]
fn consent_denied_is_terminal() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    f.store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("denied".to_string()),
                ..Default::default()
            },
        )
        .unwrap();
    assert!(!f.store.get_item(&iv).unwrap().exportable);
    assert!(f
        .store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("granted".to_string()),
                end_ms: Some(1_000),
                ..Default::default()
            }
        )
        .is_err());
}

#[test]
fn receipt_code_matches_fixed_example_through_store() {
    // record_export must hash the sorted (id, revision) snapshot exactly like
    // models::expected_receipt, whose fixed vector is pinned in models tests.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let d1 = f.doc(&batch);
    let d2 = f.doc(&batch);
    let rev1 = f.store.get_item(&d1).unwrap().revision;
    let rev2 = f.store.get_item(&d2).unwrap().revision;
    let zip = f.capture("exports/lote.zip", &[0; 512]);
    let rel = zip.strip_prefix(f.files_dir.to_str().unwrap()).unwrap();
    let rel = rel.trim_start_matches('/').to_string();
    let export = f
        .store
        .record_export(&rel, "01234567", vec![d2.clone(), d1.clone()])
        .unwrap();
    assert_eq!(
        export.expected_receipt,
        expected_receipt(&[(d1, rev1), (d2, rev2)])
    );
    assert_eq!(export.expected_receipt.len(), 8);
}

#[test]
fn receipt_confirm_and_bulk_delete_eligibility() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let keep = f.doc(&batch);
    let changed = f.doc(&batch);
    let iv = f.interview(&batch);
    let audio = f.capture("iv.aac", &[5; 64]);
    f.store.register_file(&iv, None, "audio", &audio, Some(60_000)).unwrap();
    f.consent_grant(&iv, 10_000);

    // Pending/denied interviews can never be recorded in an export.
    let pending_iv = f.interview(&batch);
    let zip = f.capture("exports/lote.zip", &[1; 256]);
    let rel = zip
        .strip_prefix(f.files_dir.to_str().unwrap())
        .unwrap()
        .trim_start_matches('/')
        .to_string();
    assert!(f
        .store
        .record_export(&rel, "89abcdef", vec![pending_iv.clone()])
        .is_err());

    let export = f
        .store
        .record_export(&rel, "89abcdef", vec![keep.clone(), changed.clone(), iv.clone()])
        .unwrap();
    // Nothing is eligible before the receipt is confirmed.
    assert!(f.store.bulk_delete_candidates(&export.id).unwrap().is_empty());
    // A wrong code never confirms.
    assert!(f.store.confirm_receipt(&export.id, "00000000").is_err());
    assert!(f.store.get_export(&export.id).unwrap().confirmed_at.is_none());
    let code = export.expected_receipt.clone();
    f.store.confirm_receipt(&export.id, &code).unwrap();

    // Change one item after the export: it drops out of the bulk set.
    f.store
        .update_ficha(&changed, Some(r#"{"title":"editado después"}"#), None, None)
        .unwrap();
    // Restrict consent after the export: the interview drops out too.
    f.store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("denied".to_string()),
                ..Default::default()
            },
        )
        .unwrap();
    let candidates = f.store.bulk_delete_candidates(&export.id).unwrap();
    assert_eq!(candidates.len(), 1);
    assert_eq!(candidates[0].item_id, keep);
}

#[test]
fn space_used_includes_export_zips() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let payload = vec![7u8; 1024];
    let photo = f.capture("p.jpg", &payload);
    f.store.add_page(&doc, &photo).unwrap();
    let zip_bytes = vec![8u8; 2048];
    let zip = f.capture("exports/lote.zip", &zip_bytes);
    let rel = zip
        .strip_prefix(f.files_dir.to_str().unwrap())
        .unwrap()
        .trim_start_matches('/')
        .to_string();
    f.store.record_export(&rel, "00112233", vec![doc]).unwrap();
    let batches = f.store.list_batches().unwrap();
    assert_eq!(batches.len(), 1);
    assert_eq!(batches[0].item_count, 1);
    assert_eq!(batches[0].space_bytes, 1024 + 2048);
}

#[test]
fn batch_deletes_only_when_empty() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    assert!(f.store.delete_batch(&batch).is_err());
    f.store.delete_item(&doc).unwrap();
    f.store.delete_batch(&batch).unwrap();
    assert!(f.store.list_batches().unwrap().is_empty());
}

#[test]
fn delete_item_soft_deletes_and_removes_files() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let photo = f.capture("p.jpg", &[1, 2, 3]);
    f.store.add_page(&doc, &photo).unwrap();
    assert!(std::path::Path::new(&photo).exists());
    f.store.delete_item(&doc).unwrap();
    // Disk bytes are gone and file rows with them.
    assert!(!std::path::Path::new(&photo).exists());
    let gone = f.store.get_item(&doc).unwrap();
    assert!(gone.deleted);
    assert!(gone.files.is_empty());
    assert!(gone.pages.is_empty());
    assert!(f.store.list_items(&batch).unwrap().is_empty());
    // A deleted interview is not exportable and cannot be recorded.
    let zip = f.capture("exports/x.zip", &[9; 16]);
    let rel = zip
        .strip_prefix(f.files_dir.to_str().unwrap())
        .unwrap()
        .trim_start_matches('/')
        .to_string();
    assert!(f.store.record_export(&rel, "aabbccdd", vec![doc]).is_err());
}

#[test]
fn register_file_streams_sha256_and_bytes() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let photo_id = f
        .store
        .create_item(
            &batch,
            "photo",
            "2026-11-23T12:00:00-03:00",
            r#"{"title":"Mesa de trabajo"}"#,
            None,
            None,
        )
        .unwrap()
        .id;
    let content: Vec<u8> = (0..=255u8).cycle().take(10_000).collect();
    let path = f.capture("foto.jpg", &content);
    let row = f.store.register_file(&photo_id, None, "original", &path, None).unwrap();
    use sha2::{Digest, Sha256};
    let digest = Sha256::digest(&content);
    let expected = digest.iter().map(|b| format!("{b:02x}")).collect::<String>();
    assert_eq!(row.sha256, expected);
    assert_eq!(row.bytes, 10_000);
    // Edited needs its original first; audio does not belong to photos.
    let other_batch = f.batch("otra");
    let photo2 = f
        .store
        .create_item(
            &other_batch,
            "photo",
            "2026-11-23T12:00:00-03:00",
            r#"{"title":"Otra"}"#,
            None,
            None,
        )
        .unwrap()
        .id;
    let ed = f.capture("ed.jpg", &[1]);
    assert!(f.store.register_file(&photo2, None, "edited", &ed, None).is_err());
    let au = f.capture("au.aac", &[2]);
    assert!(f.store.register_file(&photo_id, None, "audio", &au, Some(5)).is_err());
    // duration_ms is audio-only.
    let doc = f.doc(&batch);
    let pg = f.capture("pg.jpg", &[3]);
    let page = f.store.add_page(&doc, &pg).unwrap();
    let ed2 = f.capture("ed2.jpg", &[4]);
    assert!(f
        .store
        .register_file(&doc, Some(&page.page_id), "original", &ed2, Some(5))
        .is_err());
}

#[test]
fn ficha_requires_title_and_valid_json() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    assert!(f
        .store
        .create_item(batch.as_str(), "document", "2026-11-23T10:20:00-03:00", "not json", None, None)
        .is_err());
    // A new capture without a title gets the default one (the user fills the
    // ficha after shooting); editing the ficha later still requires a title.
    assert!(f
        .store
        .create_item(
            batch.as_str(),
            "document",
            "2026-11-23T10:20:00-03:00",
            r#"{"description":"sin título"}"#,
            None,
            None,
        )
        .is_ok());
    // captured_at must carry a time zone offset (RFC 3339).
    assert!(f
        .store
        .create_item(
            batch.as_str(),
            "document",
            "2026-11-23",
            r#"{"title":"x"}"#,
            None,
            None,
        )
        .is_err());
    let doc = f.doc(&batch);
    assert!(f
        .store
        .update_ficha(&doc, Some(r#"{"description":"sigue sin título"}"#), None, None)
        .is_err());
    // Participants default to empty and validate roles.
    let iv = f.interview(&batch);
    assert!(f
        .store
        .update_ficha(&iv, None, Some(r#"[{"name":"X","role":"cameraman"}]"#), None)
        .is_err());
    let detail = f
        .store
        .update_ficha(&iv, None, Some(r#"[{"name":"J.","role":"interviewee"}]"#), None)
        .unwrap();
    assert_eq!(detail.revision, 2);
}

#[test]
fn photo_items_take_no_pages_and_documents_take_no_loose_files() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let photo_id = f
        .store
        .create_item(
            &batch,
            "photo",
            "2026-11-23T12:00:00-03:00",
            r#"{"title":"F"}"#,
            None,
            None,
        )
        .unwrap()
        .id;
    let p = f.capture("f.jpg", &[1, 2]);
    assert!(f.store.add_page(&photo_id, &p).is_err());
    let doc = f.doc(&batch);
    let loose = f.capture("loose.jpg", &[3]);
    assert!(f.store.register_file(&doc, None, "original", &loose, None).is_err());
}

#[test]
fn markers_stay_inside_the_audio() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let audio = f.capture("iv.aac", &[6; 32]);
    f.store.register_file(&iv, None, "audio", &audio, Some(60_000)).unwrap();
    assert!(f.store.add_marker(&iv, -1, "x").is_err());
    // F3: a few ms past the frame duration clamp onto it.
    assert_eq!(f.store.add_marker(&iv, 60_001, "x").unwrap().ms, 60_000);
    assert!(f.store.add_marker(&iv, 61_501, "x").is_err());
    assert!(f.store.add_marker(&iv, 60_000, "corte").unwrap().id > 0);
    assert_eq!(f.store.list_markers(&iv).unwrap().len(), 2);
}

#[test]
fn marker_ms_clamped_within_tolerance_at_insert() {
    // F3: wall-clock marker ms can exceed the frame-based duration by a
    // few ms; the insert clamps it back instead of rejecting.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let audio = f.capture("iv.aac", &[6; 32]);
    f.store.register_file(&iv, None, "audio", &audio, Some(60_000)).unwrap();
    assert_eq!(f.store.add_marker(&iv, 60_000, "edge").unwrap().ms, 60_000);
    assert_eq!(f.store.add_marker(&iv, 61_500, "limit").unwrap().ms, 60_000);
    let err = f.store.add_marker(&iv, 61_501, "far").unwrap_err();
    assert_eq!(err, "marker ms is past the audio");
}

#[test]
fn register_audio_clamps_existing_overrun_markers() {
    // F3: markers added before the audio was registered clamp onto the
    // fresh duration when the excess fits; a larger excess stays as-is
    // (today's behavior) and the register bumps the revision once.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let audio = f.capture("iv.aac", &[6; 32]);
    f.store.add_marker(&iv, 1_000, "near").unwrap();
    f.store.add_marker(&iv, 5_000, "within").unwrap();
    f.store.add_marker(&iv, 6_000, "far").unwrap();
    let before = f.store.get_item(&iv).unwrap().revision;
    f.store.register_file(&iv, None, "audio", &audio, Some(4_000)).unwrap();
    let marks = f.store.list_markers(&iv).unwrap();
    let ms_by_text = |text: &str| marks.iter().find(|m| m.text == text).unwrap().ms;
    assert_eq!(ms_by_text("near"), 1_000);
    assert_eq!(ms_by_text("within"), 4_000);
    assert_eq!(ms_by_text("far"), 6_000);
    assert_eq!(f.store.get_item(&iv).unwrap().revision, before + 1);
}

#[test]
fn settings_round_trip() {
    let f = Fixture::new();
    assert!(f.store.get_setting("missing.key").unwrap().is_none());
    f.store.set_setting("language", "en").unwrap();
    assert_eq!(f.store.get_setting("language").unwrap().as_deref(), Some("en"));
    f.store.set_setting("gps.enabled", "true").unwrap();
    assert_eq!(
        f.store.get_setting("gps.enabled").unwrap().as_deref(),
        Some("true")
    );
}

#[test]
fn reedit_replaces_the_page_edited_reference() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let orig = f.capture("p.jpg", &[1, 2, 3, 4]);
    let page = f.store.add_page(&doc, &orig).unwrap();
    let rev_after_page = f.store.get_item(&doc).unwrap().revision;

    let ed1 = f.capture("p-edited-1.jpg", &[5, 6]);
    f.store.add_edited(&page.page_id, &ed1, None).unwrap();
    let first = f
        .store
        .get_item(&doc)
        .unwrap()
        .pages
        .into_iter()
        .find(|p| p.page_id == page.page_id)
        .unwrap()
        .files
        .into_iter()
        .find(|x| x.role == "edited")
        .unwrap();
    assert!(std::path::Path::new(&ed1).exists());

    // Re-editing creates another edited file and replaces the reference:
    // the manifest keeps only the latest edited per page.
    let ed2 = f.capture("p-edited-2.jpg", &[7, 8, 9]);
    f.store.add_edited(&page.page_id, &ed2, None).unwrap();
    let files = f
        .store
        .get_item(&doc)
        .unwrap()
        .pages
        .into_iter()
        .find(|p| p.page_id == page.page_id)
        .unwrap()
        .files;
    assert_eq!(files.len(), 2);
    assert!(files.iter().any(|x| x.role == "original"));
    let edited: Vec<_> = files.iter().filter(|x| x.role == "edited").collect();
    assert_eq!(edited.len(), 1);
    assert_ne!(edited[0].sha256, first.sha256);
    // The superseded edited bytes leave the disk with their row.
    assert!(!std::path::Path::new(&ed1).exists());
    assert!(std::path::Path::new(&ed2).exists());
    // Each edit is exactly one revision bump.
    assert_eq!(
        f.store.get_item(&doc).unwrap().revision,
        rev_after_page + 2
    );
}

#[test]
fn photo_edited_replaces_the_single_edited_version() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let photo_id = f
        .store
        .create_item(
            &batch,
            "photo",
            "2026-11-23T12:00:00-03:00",
            r#"{"title":"Mesa de trabajo"}"#,
            None,
            None,
        )
        .unwrap()
        .id;
    let orig = f.capture("foto.jpg", &[1, 2, 3]);
    f.store
        .register_file(&photo_id, None, "original", &orig, None)
        .unwrap();
    let ed1 = f.capture("foto-edited-1.jpg", &[4, 5]);
    f.store
        .register_file(&photo_id, None, "edited", &ed1, None)
        .unwrap();
    let ed2 = f.capture("foto-edited-2.jpg", &[6, 7, 8]);
    f.store
        .register_file(&photo_id, None, "edited", &ed2, None)
        .unwrap();
    let files = f.store.get_item(&photo_id).unwrap().files;
    assert_eq!(files.len(), 2);
    let edited: Vec<_> = files.iter().filter(|x| x.role == "edited").collect();
    assert_eq!(edited.len(), 1);
    assert!(edited[0].page_id.is_none());
    assert!(!std::path::Path::new(&ed1).exists());
    assert!(std::path::Path::new(&ed2).exists());
}

#[test]
fn batch_names_validate_and_rename_stamps() {
    let f = Fixture::new();
    assert!(f.store.create_batch("").is_err());
    assert!(f.store.create_batch(&"x".repeat(201)).is_err());
    let b = f.store.create_batch("caja 12").unwrap();
    let renamed = f.store.rename_batch(&b.id, "caja 13").unwrap();
    assert_eq!(renamed.name, "caja 13");
    assert!(renamed.renamed_at.is_some());
    assert!(f.store.rename_batch(&b.id, "").is_err());
}

#[test]
fn new_capture_without_title_gets_numbered_title() {
    // R6 S6a: untouched or blank titles become `Documento 00001` and
    // friends; the explicit-title case below keeps its title and takes
    // no number.
    let f = Fixture::new();
    let batch = f.batch("Caja 1");
    for (kind, expected) in [
        ("document", "Documento 00001"),
        ("photo", "Foto 00001"),
        ("interview", "Entrevista 00001"),
    ] {
        let item = f
            .store
            .create_item(&batch, kind, "2026-11-24T01:53:00-03:00", "{}", None, None)
            .unwrap();
        let detail = f.store.get_item(&item.id).unwrap();
        assert_eq!(detail.metadata["title"], expected);
        assert!(detail.provisional_fields.is_empty());
    }
    let blank = f
        .store
        .create_item(&batch, "document", "2026-11-24T01:53:00-03:00", r#"{"title":"  "}"#, None, None)
        .unwrap();
    assert_eq!(f.store.get_item(&blank.id).unwrap().metadata["title"], "Documento 00002");
}

#[test]
fn export_zip_name_carries_timestamp_and_never_overwrites() {
    use crate::export::{build_package, export_zip_name, export_zip_name_with_stamp};

    // Pure: sanitized stem + explicit stamp.
    let name = export_zip_name_with_stamp("Archivo General, caja 12", "abc", "20261124-0315");
    assert_eq!(name, "Archivo General, caja 12-20261124-0315.entropia.zip");
    let tricky = export_zip_name_with_stamp("a/b\\c:d", "id", "20261124-0315");
    assert!(!tricky.contains('/'));
    assert!(!tricky.contains('\\'));
    assert!(tricky.contains("20261124-0315"));
    assert!(tricky.ends_with(".entropia.zip"));

    // Live: the default name carries a `yyyymmdd-hhmm` stamp.
    let live = export_zip_name("caja 12", "abc");
    assert!(live.starts_with("caja 12-"));
    assert!(live.ends_with(".entropia.zip"));
    let stamp = live
        .trim_start_matches("caja 12-")
        .trim_end_matches(".entropia.zip");
    assert_eq!(stamp.len(), 13, "stamp must be yyyymmdd-hhmm, got {stamp}");
    assert!(stamp[..8].bytes().all(|b| b.is_ascii_digit()));
    assert_eq!(&stamp[8..9], "-");
    assert!(stamp[9..].bytes().all(|b| b.is_ascii_digit()));

    // Two builds of the same batch never share a path, even in the same minute.
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let photo = f.capture("p.jpg", &[1, 2, 3, 4, 5]);
    f.store.add_page(&doc, &photo).unwrap();
    let first = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let second = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    assert_ne!(first.zip_rel, second.zip_rel);
    assert!(cache.join(&first.zip_rel).is_file());
    assert!(cache.join(&second.zip_rel).is_file());
}

#[test]
fn receipt_confirm_normalizes_case_and_spaces() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let d1 = f.doc(&batch);
    let zip = f.capture("exports/lote.zip", &[0; 512]);
    let rel = zip
        .strip_prefix(f.files_dir.to_str().unwrap())
        .unwrap()
        .trim_start_matches('/')
        .to_string();
    let export = f.store.record_export(&rel, "01234567", vec![d1]).unwrap();
    assert!(export.confirmed_at.is_none());
    // Uppercase with surrounding spaces still confirms.
    let typed = format!("  {}  ", export.expected_receipt.to_uppercase());
    let confirmed = f.store.confirm_receipt(&export.id, &typed).unwrap();
    assert!(confirmed.confirmed_at.is_some());
    // A wrong code never confirms.
    let f2 = Fixture::new();
    let b2 = f2.batch("otra");
    let d2 = f2.doc(&b2);
    let z2 = f2.capture("exports/lote.zip", &[1; 512]);
    let r2 = z2
        .strip_prefix(f2.files_dir.to_str().unwrap())
        .unwrap()
        .trim_start_matches('/')
        .to_string();
    let e2 = f2.store.record_export(&r2, "89abcdef", vec![d2]).unwrap();
    assert!(f2.store.confirm_receipt(&e2.id, "  00000000  ").is_err());
    assert!(f2.store.get_export(&e2.id).unwrap().confirmed_at.is_none());
}

#[test]
fn confirm_requires_the_exact_expected_code() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let d1 = f.doc(&batch);
    let zip = f.capture("exports/lote.zip", &[0; 512]);
    let rel = zip
        .strip_prefix(f.files_dir.to_str().unwrap())
        .unwrap()
        .trim_start_matches('/')
        .to_string();
    let export = f.store.record_export(&rel, "01234567", vec![d1]).unwrap();
    // Another well-formed 8-hex code is rejected with the stable literal.
    let other = if export.expected_receipt == "00000000" {
        "ffffffff"
    } else {
        "00000000"
    };
    let err = f.store.confirm_receipt(&export.id, other).unwrap_err();
    assert_eq!(err, "receipt code does not match");
    assert!(f.store.get_export(&export.id).unwrap().confirmed_at.is_none());
    // Unknown exports keep the stable literal the UI maps.
    assert_eq!(
        f.store
            .confirm_receipt("missing-export", &export.expected_receipt)
            .unwrap_err(),
        "export not found"
    );
}

#[test]
fn unconfirm_resets_confirmation_without_deleting_anything() {
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(cache.join("export")).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    std::fs::write(cache.join("export/lote.zip"), vec![7u8; 256]).unwrap();
    let export = f
        .store
        .record_export("export/lote.zip", "89abcdef", vec![doc.clone()])
        .unwrap();
    let code = export.expected_receipt.clone();
    f.store.confirm_receipt(&export.id, &code).unwrap();
    assert!(f.store.get_export(&export.id).unwrap().confirmed_at.is_some());
    // Undo: back to unconfirmed, bulk delete no longer offered.
    let undone = f.store.unconfirm_receipt(&export.id).unwrap();
    assert!(undone.confirmed_at.is_none());
    assert!(f.store.bulk_delete_candidates(&export.id).unwrap().is_empty());
    assert!(f.store.bulk_delete(&export.id).is_err());
    // Nothing was deleted: the item, its row and the zip all survive.
    assert!(!f.store.get_item(&doc).unwrap().deleted);
    assert!(cache.join("export/lote.zip").exists());
    assert!(f.store.get_export(&export.id).is_ok());
    // Confirming again with the same expected code still works.
    f.store.confirm_receipt(&export.id, &code).unwrap();
    assert!(f.store.get_export(&export.id).unwrap().confirmed_at.is_some());
}

#[test]
fn unconfirm_unknown_export_errors() {
    let f = Fixture::new();
    assert_eq!(
        f.store.unconfirm_receipt("missing-export").unwrap_err(),
        "export not found"
    );
}

#[test]
fn list_exports_shows_batch_packages_with_size_and_confirmation() {
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(cache.join("export")).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let bytes = vec![9u8; 1024];
    std::fs::write(cache.join("export/lote.zip"), &bytes).unwrap();
    let export = f
        .store
        .record_export("export/lote.zip", "00112233", vec![doc.clone()])
        .unwrap();
    let listed = f.store.list_exports(&batch).unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].id, export.id);
    assert_eq!(listed[0].size_bytes, 1024);
    assert_eq!(listed[0].item_count, 1);
    assert_eq!(listed[0].fingerprint, "00112233");
    assert_eq!(listed[0].expected_receipt, export.expected_receipt);
    assert_eq!(listed[0].confirmed_at, None);
    assert_eq!(listed[0].items.len(), 1);
    assert_eq!(listed[0].items[0].item_id, doc);
    // After confirming, the listing shows it.
    f.store.confirm_receipt(&export.id, &export.expected_receipt).unwrap();
    let listed = f.store.list_exports(&batch).unwrap();
    assert!(listed[0].confirmed_at.is_some());
    // Another batch sees none of this; unknown batches error.
    let other = f.batch("otra");
    assert!(f.store.list_exports(&other).unwrap().is_empty());
    assert!(f.store.list_exports("missing-batch").is_err());
}

#[test]
fn bulk_delete_removes_exactly_the_unchanged_exported_set_and_its_zip() {
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(cache.join("export")).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let keep = f.doc(&batch);
    let changed = f.doc(&batch);
    let photo = f.capture("p.jpg", &[1, 2, 3]);
    f.store.add_page(&keep, &photo).unwrap();
    let iv = f.interview(&batch);
    let audio = f.capture("iv.aac", &[5; 64]);
    f.store.register_file(&iv, None, "audio", &audio, Some(60_000)).unwrap();
    f.consent_grant(&iv, 10_000);
    // Never exported: must survive any bulk delete.
    let outsider = f.doc(&batch);
    std::fs::write(cache.join("export/lote.zip"), vec![7u8; 256]).unwrap();
    let export = f
        .store
        .record_export(
            "export/lote.zip",
            "89abcdef",
            vec![keep.clone(), changed.clone(), iv.clone()],
        )
        .unwrap();
    // Unconfirmed exports never delete in bulk.
    assert!(f.store.bulk_delete(&export.id).is_err());
    f.store.confirm_receipt(&export.id, &export.expected_receipt).unwrap();
    // Change one item and restrict consent after the export: both drop out.
    f.store
        .update_ficha(&changed, Some(r#"{"title":"editado después"}"#), None, None)
        .unwrap();
    f.store
        .set_consent(
            &iv,
            ConsentUpdate {
                status: Some("denied".to_string()),
                ..Default::default()
            },
        )
        .unwrap();
    let deleted = f.store.bulk_delete(&export.id).unwrap();
    assert_eq!(deleted, vec![keep.clone()]);
    // The kept item is gone with its bytes; the rest stays.
    assert!(!std::path::Path::new(&photo).exists());
    assert!(f.store.get_item(&keep).unwrap().deleted);
    assert!(!f.store.get_item(&changed).unwrap().deleted);
    assert!(!f.store.get_item(&iv).unwrap().deleted);
    assert!(!f.store.get_item(&outsider).unwrap().deleted);
    // The export zip is gone and its record with it; repeating fails.
    assert!(!cache.join("export/lote.zip").exists());
    assert!(f.store.get_export(&export.id).is_err());
    assert!(f.store.bulk_delete(&export.id).is_err());
}

#[test]
fn delete_export_removes_only_the_zip() {
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(cache.join("export")).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let photo = f.capture("p.jpg", &[1, 2, 3]);
    f.store.add_page(&doc, &photo).unwrap();
    std::fs::write(cache.join("export/lote.zip"), vec![7u8; 128]).unwrap();
    let export = f
        .store
        .record_export("export/lote.zip", "aabbccdd", vec![doc.clone()])
        .unwrap();
    f.store.delete_export(&export.id).unwrap();
    assert!(!cache.join("export/lote.zip").exists());
    assert!(f.store.get_export(&export.id).is_err());
    assert!(f.store.list_exports(&batch).unwrap().is_empty());
    // Items and their bytes stay.
    assert!(!f.store.get_item(&doc).unwrap().deleted);
    assert!(std::path::Path::new(&photo).exists());
    // Unknown exports error.
    assert!(f.store.delete_export(&export.id).is_err());
}

#[test]
fn space_used_counts_every_export_zip_once() {
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(cache.join("export")).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let photo = f.capture("p.jpg", &[7u8; 1024]);
    f.store.add_page(&doc, &photo).unwrap();
    std::fs::write(cache.join("export/a.zip"), vec![8u8; 2048]).unwrap();
    std::fs::write(cache.join("export/b.zip"), vec![8u8; 512]).unwrap();
    f.store.record_export("export/a.zip", "00112233", vec![doc.clone()]).unwrap();
    f.store.record_export("export/b.zip", "44556677", vec![doc]).unwrap();
    let batches = f.store.list_batches().unwrap();
    assert_eq!(batches.len(), 1);
    assert_eq!(batches[0].space_bytes, 1024 + 2048 + 512);
}

#[test]
fn consent_formula_version_bumps_only_on_change() {
    let f = Fixture::new();
    let first = f.store.set_consent_formula("Hola {entrevistado}").unwrap();
    assert_eq!(first.formula, "Hola {entrevistado}");
    assert_eq!(first.formula_version, 2);
    // Same text: no bump.
    let same = f.store.set_consent_formula("Hola {entrevistado}").unwrap();
    assert_eq!(same.formula_version, 2);
    // New text: bump again, and interviews snapshot the new version.
    let second = f.store.set_consent_formula("Otra fórmula {proyecto}").unwrap();
    assert_eq!(second.formula_version, 3);
    assert_eq!(f.store.get_setting("consent.formula").unwrap().as_deref(), Some("Otra fórmula {proyecto}"));
    assert_eq!(
        f.store.get_setting("consent.formula_version").unwrap().as_deref(),
        Some("3")
    );
    // Too long is rejected and keeps the stored text.
    assert!(f.store.set_consent_formula(&"x".repeat(2001)).is_err());
    assert_eq!(f.store.get_setting("consent.formula").unwrap().as_deref(), Some("Otra fórmula {proyecto}"));
}

#[test]
fn add_edited_defaults_filter_to_original() {
    // T8 S6a: no filter recorded means the pre-filter pipeline (`original`).
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let orig = f.capture("p.jpg", &[1, 2, 3, 4]);
    let page = f.store.add_page(&doc, &orig).unwrap();
    let ed = f.capture("p-edited.jpg", &[5, 6]);
    let row = f.store.add_edited(&page.page_id, &ed, None).unwrap();
    assert_eq!(row.filter, "original");
    let stored = f
        .store
        .get_item(&doc)
        .unwrap()
        .pages
        .into_iter()
        .find(|p| p.page_id == page.page_id)
        .unwrap()
        .files
        .into_iter()
        .find(|x| x.role == "edited")
        .unwrap();
    assert_eq!(stored.filter, "original");
}

#[test]
fn add_edited_persists_filter_and_bumps_revision_once() {
    // T8 S6a: the filter travels with the page edit and each edit is
    // exactly one revision bump, as before.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let orig = f.capture("p.jpg", &[1, 2, 3, 4]);
    let page = f.store.add_page(&doc, &orig).unwrap();
    let rev_after_page = f.store.get_item(&doc).unwrap().revision;

    let ed1 = f.capture("p-edited-1.jpg", &[5, 6]);
    let row1 = f
        .store
        .add_edited(&page.page_id, &ed1, Some("bw".to_string()))
        .unwrap();
    assert_eq!(row1.filter, "bw");
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev_after_page + 1);

    let ed2 = f.capture("p-edited-2.jpg", &[7, 8, 9]);
    let row2 = f
        .store
        .add_edited(&page.page_id, &ed2, Some("enhanced".to_string()))
        .unwrap();
    assert_eq!(row2.filter, "enhanced");
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev_after_page + 2);

    // The manifest keeps only the latest edited per page, with its filter.
    let files = f
        .store
        .get_item(&doc)
        .unwrap()
        .pages
        .into_iter()
        .find(|p| p.page_id == page.page_id)
        .unwrap()
        .files;
    let edited: Vec<_> = files.iter().filter(|x| x.role == "edited").collect();
    assert_eq!(edited.len(), 1);
    assert_eq!(edited[0].filter, "enhanced");
}

#[test]
fn add_edited_rejects_unknown_filter() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let orig = f.capture("p.jpg", &[1, 2, 3, 4]);
    let page = f.store.add_page(&doc, &orig).unwrap();
    let rev_before = f.store.get_item(&doc).unwrap().revision;
    let ed = f.capture("p-edited.jpg", &[5, 6]);
    let err = f
        .store
        .add_edited(&page.page_id, &ed, Some("sepia".to_string()))
        .unwrap_err();
    assert!(err.contains("filter must be"), "unexpected error: {err}");
    // A rejected filter stores nothing and bumps no revision.
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev_before);
    assert!(std::path::Path::new(&ed).exists());
}

// --- R6 S6a: numbered titles --------------------------------------------

#[test]
fn numbered_titles_count_per_type_and_never_reuse() {
    let f = Fixture::new();
    let batch = f.batch("Caja 1");
    let at = "2026-11-24T10:00:00-03:00";
    let d1 = f.store.create_item(&batch, "document", at, "{}", None, None).unwrap();
    let d2 = f.store.create_item(&batch, "document", at, "{}", None, None).unwrap();
    let p1 = f.store.create_item(&batch, "photo", at, "{}", None, None).unwrap();
    assert_eq!(f.store.get_item(&d1.id).unwrap().metadata["title"], "Documento 00001");
    assert_eq!(f.store.get_item(&d2.id).unwrap().metadata["title"], "Documento 00002");
    assert_eq!(f.store.get_item(&p1.id).unwrap().metadata["title"], "Foto 00001");
    // An explicit title keeps its text and takes no number.
    let named = f
        .store
        .create_item(&batch, "document", at, r#"{"title":"Carta"}"#, None, None)
        .unwrap();
    assert_eq!(f.store.get_item(&named.id).unwrap().metadata["title"], "Carta");
    let d3 = f.store.create_item(&batch, "document", at, "{}", None, None).unwrap();
    assert_eq!(f.store.get_item(&d3.id).unwrap().metadata["title"], "Documento 00003");
    // Deleting items never reuses numbers.
    f.store.delete_item(&d1.id).unwrap();
    f.store.delete_item(&d2.id).unwrap();
    let d4 = f.store.create_item(&batch, "document", at, "{}", None, None).unwrap();
    assert_eq!(f.store.get_item(&d4.id).unwrap().metadata["title"], "Documento 00004");
}

#[test]
fn numbered_titles_follow_the_app_language() {
    let f = Fixture::new();
    f.store.set_setting("language", "en").unwrap();
    let batch = f.batch("Box 1");
    let at = "2026-11-24T10:00:00-03:00";
    let d = f.store.create_item(&batch, "document", at, "{}", None, None).unwrap();
    let p = f.store.create_item(&batch, "photo", at, "{}", None, None).unwrap();
    let i = f.store.create_item(&batch, "interview", at, "{}", None, None).unwrap();
    assert_eq!(f.store.get_item(&d.id).unwrap().metadata["title"], "Document 00001");
    assert_eq!(f.store.get_item(&p.id).unwrap().metadata["title"], "Photo 00001");
    assert_eq!(f.store.get_item(&i.id).unwrap().metadata["title"], "Interview 00001");
}

#[test]
fn title_counter_keys_are_rejected_through_set_setting() {
    // A1: counters live in settings rows but are managed by the store;
    // a stray write must not restart numbering (duplicates).
    let f = Fixture::new();
    assert!(f.store.set_setting("title.counter.document", "99").is_err());
    assert!(f.store.set_setting("title.counter.photo", "x").is_err());
    assert!(f.store.set_setting("title.counter", "1").is_err());
    // Ordinary keys still work, and numbering is unaffected.
    f.store.set_setting("language", "en").unwrap();
    let batch = f.batch("Box 1");
    let d = f
        .store
        .create_item(&batch, "document", "2026-11-24T10:00:00-03:00", "{}", None, None)
        .unwrap();
    assert_eq!(f.store.get_item(&d.id).unwrap().metadata["title"], "Document 00001");
}

#[test]
fn title_counter_recovers_from_corrupt_values_and_existing_titles() {
    // A1: next = max(stored counter, highest existing numbered title) + 1.
    // A non-numeric stored value (legacy/corrupt row) never restarts
    // numbering, and user-supplied numbered titles count too.
    let base = std::env::temp_dir().join(format!(
        "entropia-counter-robust-test-{}-{}",
        std::process::id(),
        uuid::Uuid::new_v4()
    ));
    let files_dir = base.join("files");
    let db_path = base.join("store.db");
    let at = "2026-11-24T10:00:00-03:00";
    let batch = {
        let store = Store::open(&db_path, &files_dir).unwrap();
        let batch = store.create_batch("Caja 1").unwrap().id;
        for _ in 0..3 {
            store.create_item(&batch, "document", at, "{}", None, None).unwrap();
        }
        // A user-supplied numbered title counts as taken.
        store
            .create_item(&batch, "document", at, r#"{"title":"Documento 00007"}"#, None, None)
            .unwrap();
        batch
    };
    // Corrupt the stored counter behind the store's back (set_setting
    // rejects these keys, so only direct SQL or an older build can do it).
    {
        let conn = rusqlite::Connection::open(&db_path).unwrap();
        conn.execute(
            "UPDATE settings SET value = 'abc' WHERE key = 'title.counter.document'",
            [],
        )
        .unwrap();
    }
    let store = Store::open(&db_path, &files_dir).unwrap();
    let next = store.create_item(&batch, "document", at, "{}", None, None).unwrap();
    assert_eq!(
        store.get_item(&next.id).unwrap().metadata["title"],
        "Documento 00008"
    );
    let _ = std::fs::remove_dir_all(&base);
}

#[test]
fn title_counter_survives_reopen() {
    // The counter lives in the Rust store (settings rows), so a restart
    // keeps numbering without reuse.
    let base = std::env::temp_dir().join(format!(
        "entropia-counter-test-{}-{}",
        std::process::id(),
        uuid::Uuid::new_v4()
    ));
    let files_dir = base.join("files");
    let db_path = base.join("store.db");
    let batch = {
        let store = Store::open(&db_path, &files_dir).unwrap();
        let batch = store.create_batch("Caja 1").unwrap().id;
        let first = store
            .create_item(&batch, "document", "2026-11-24T10:00:00-03:00", "{}", None, None)
            .unwrap();
        assert_eq!(store.get_item(&first.id).unwrap().metadata["title"], "Documento 00001");
        batch
    };
    let store = Store::open(&db_path, &files_dir).unwrap();
    let second = store
        .create_item(&batch, "document", "2026-11-24T10:00:00-03:00", "{}", None, None)
        .unwrap();
    assert_eq!(store.get_item(&second.id).unwrap().metadata["title"], "Documento 00002");
    let _ = std::fs::remove_dir_all(&base);
}

// --- R6 S6c: provisional marks ------------------------------------------

#[test]
fn provisional_marks_store_and_clear_on_edit_or_confirm() {
    let f = Fixture::new();
    let batch = f.batch("Caja 1");
    let at = "2026-11-24T10:00:00-03:00";
    let doc = f
        .store
        .create_item(
            &batch,
            "document",
            at,
            r#"{"title":"Carta","date":"2026-11-24 10:00","coverage":"-34.90, -56.16"}"#,
            None,
            Some(r#"["coverage","date"]"#),
        )
        .unwrap();
    // Stored sorted and deduplicated.
    assert_eq!(
        f.store.get_item(&doc.id).unwrap().provisional_fields,
        vec!["coverage".to_string(), "date".to_string()]
    );
    // Editing one marked field clears only that mark (and bumps once).
    let rev_before = f.store.get_item(&doc.id).unwrap().revision;
    let updated = f
        .store
        .update_ficha(
            &doc.id,
            Some(r#"{"title":"Carta","date":"1923?","coverage":"-34.90, -56.16"}"#),
            None,
            None,
        )
        .unwrap();
    assert_eq!(updated.provisional_fields, vec!["coverage".to_string()]);
    assert_eq!(updated.revision, rev_before + 1);
    // Confirming without editing clears the rest, explicitly.
    let confirmed = f
        .store
        .update_ficha(&doc.id, None, None, Some(r#"["coverage"]"#))
        .unwrap();
    assert!(confirmed.provisional_fields.is_empty());
    // Saving identical values without a confirm keeps the marks.
    let doc2 = f
        .store
        .create_item(
            &batch,
            "photo",
            at,
            r#"{"title":"Foto","date":"2026-11-24 10:00"}"#,
            None,
            Some(r#"["date"]"#),
        )
        .unwrap();
    let untouched = f
        .store
        .update_ficha(
            &doc2.id,
            Some(r#"{"title":"Foto","date":"2026-11-24 10:00"}"#),
            None,
            None,
        )
        .unwrap();
    assert_eq!(untouched.provisional_fields, vec!["date".to_string()]);
}

#[test]
fn provisional_marks_rejected_for_interviews_and_unknown_fields() {
    let f = Fixture::new();
    let batch = f.batch("Caja 1");
    let at = "2026-11-24T10:00:00-03:00";
    // Interviews are never marked (S6b trusts the recording time/place).
    assert!(f
        .store
        .create_item(&batch, "interview", at, r#"{"title":"E"}"#, None, Some(r#"["date"]"#))
        .is_err());
    // Only date/coverage may be marked, as a JSON array.
    assert!(f
        .store
        .create_item(&batch, "document", at, r#"{"title":"D"}"#, None, Some(r#"["title"]"#))
        .is_err());
    assert!(f
        .store
        .create_item(&batch, "document", at, r#"{"title":"D"}"#, None, Some(r#""date""#))
        .is_err());
    // Clearing unknown fields is rejected too.
    let doc = f
        .store
        .create_item(&batch, "document", at, r#"{"title":"D"}"#, None, None)
        .unwrap();
    assert!(f.store.update_ficha(&doc.id, None, None, Some(r#"["title"]"#)).is_err());
    // Nothing to update still errors, even with an empty clear list only.
    assert!(f.store.update_ficha(&doc.id, None, None, None).is_err());
}

#[test]
fn huge_hand_typed_number_does_not_overflow_the_title_counter() {
    let f = Fixture::new();
    let batch = f.batch("Caja 1");
    f.store
        .create_item(
            &batch,
            "document",
            "2026-11-24T01:53:00-03:00",
            r#"{"title":"Documento 9223372036854775807"}"#,
            None,
            None,
        )
        .unwrap();
    let next = f
        .store
        .create_item(&batch, "document", "2026-11-24T01:54:00-03:00", "{}", None, None)
        .unwrap();
    assert_eq!(f.store.get_item(&next.id).unwrap().metadata["title"], "Documento 00001");
}

#[test]
fn edit_state_round_trips_without_touching_the_revision() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let orig = f.capture("p.jpg", &[1, 2, 3, 4]);
    let page = f.store.add_page(&doc, &orig).unwrap();
    let rev = f.store.get_item(&doc).unwrap().revision;

    assert_eq!(f.store.get_edit_state(&page.page_id).unwrap(), None);
    let params = r#"{"quarterTurns":3,"straighten":-1.5,"filter":"bw"}"#;
    f.store.set_edit_state(&page.page_id, params).unwrap();
    assert_eq!(
        f.store.get_edit_state(&page.page_id).unwrap().as_deref(),
        Some(params)
    );
    // Phone-local UI state: no revision bump.
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev);
    f.store.clear_edit_state(&page.page_id).unwrap();
    assert_eq!(f.store.get_edit_state(&page.page_id).unwrap(), None);
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev);
}

#[test]
fn edit_state_rejects_garbage() {
    let f = Fixture::new();
    assert!(f.store.set_edit_state("", r#"{}"#).is_err());
    assert!(f.store.set_edit_state("pg1", "no-json").is_err());
    assert!(f.store.set_edit_state("pg1", "[1,2]").is_err());
    assert_eq!(f.store.get_edit_state("pg1").unwrap(), None);
}

#[test]
fn remove_page_edited_restores_the_original() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let orig = f.capture("p.jpg", &[1, 2, 3, 4]);
    let page = f.store.add_page(&doc, &orig).unwrap();
    let ed = f.capture("p-edited.jpg", &[5, 6]);
    f.store.add_edited(&page.page_id, &ed, Some("bw".to_string())).unwrap();
    let params = r#"{"quarterTurns":1}"#;
    f.store.set_edit_state(&page.page_id, params).unwrap();
    let rev = f.store.get_item(&doc).unwrap().revision;

    assert!(f.store.remove_page_edited(&page.page_id).unwrap());
    let files = f
        .store
        .get_item(&doc)
        .unwrap()
        .pages
        .into_iter()
        .find(|p| p.page_id == page.page_id)
        .unwrap()
        .files;
    // Only the original survives, untouched; the edited bytes are gone.
    assert_eq!(files.len(), 1);
    assert_eq!(files[0].role, "original");
    assert!(std::path::Path::new(&orig).exists());
    assert!(!std::path::Path::new(&ed).exists());
    // The stored params leave with the edit, in a single revision bump.
    assert_eq!(f.store.get_edit_state(&page.page_id).unwrap(), None);
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev + 1);

    // Removing again is a no-op success without a revision bump.
    assert!(!f.store.remove_page_edited(&page.page_id).unwrap());
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev + 1);
}

#[test]
fn remove_page_edited_needs_its_page() {
    let f = Fixture::new();
    assert!(f.store.remove_page_edited("pagina-fantasma").is_err());
}

// R7c R3-007: edit_state rows must die with their page/item/batch — never
// outlive them as orphans.
#[test]
fn delete_page_drops_its_edit_state() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page1 = f.store.add_page(&doc, &f.capture("p1.jpg", &[1])).unwrap();
    let page2 = f.store.add_page(&doc, &f.capture("p2.jpg", &[2])).unwrap();
    f.store.set_edit_state(&page1.page_id, r#"{"quarterTurns":1}"#).unwrap();
    f.store.set_edit_state(&page2.page_id, r#"{"quarterTurns":2}"#).unwrap();
    f.store.delete_page(&page1.page_id).unwrap();
    assert_eq!(f.store.get_edit_state(&page1.page_id).unwrap(), None);
    // The surviving page keeps its params.
    assert_eq!(
        f.store.get_edit_state(&page2.page_id).unwrap().as_deref(),
        Some(r#"{"quarterTurns":2}"#)
    );
}

#[test]
fn delete_item_drops_item_and_page_edit_states() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1])).unwrap();
    f.store.set_edit_state(&page.page_id, r#"{"quarterTurns":1}"#).unwrap();
    f.store.set_edit_state(&doc, r#"{"quarterTurns":2}"#).unwrap();
    f.store.delete_item(&doc).unwrap();
    assert_eq!(f.store.get_edit_state(&page.page_id).unwrap(), None);
    assert_eq!(f.store.get_edit_state(&doc).unwrap(), None);
}

#[test]
fn delete_batch_purges_edit_states_of_its_tombstones() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1])).unwrap();
    f.store.delete_item(&doc).unwrap();
    // A stale row as left behind by the pre-R7c builds (orphaned by
    // delete_item): purging the batch must take it with the tombstone.
    f.store.set_edit_state(&page.page_id, r#"{"quarterTurns":1}"#).unwrap();
    f.store.set_edit_state(&doc, r#"{"quarterTurns":2}"#).unwrap();
    f.store.delete_batch(&batch).unwrap();
    assert_eq!(f.store.get_edit_state(&page.page_id).unwrap(), None);
    assert_eq!(f.store.get_edit_state(&doc).unwrap(), None);
}

// R12 R7c R3-003: sweeping one batch's edit_state rows must not touch
// another batch's rows — for page, item and batch deletes alike. Every
// row below belongs to a live page/item, so the batch purge's dangling
// sweep has no excuse to take them either.
#[test]
fn edit_state_sweep_never_touches_other_batches() {
    let f = Fixture::new();
    let batch_a = f.batch("caja A");
    let batch_b = f.batch("caja B");
    let doc_a = f.doc(&batch_a);
    let page_a = f
        .store
        .add_page(&doc_a, &f.capture("a.jpg", &[1]))
        .unwrap();
    // Documents keep at least one page: a second one survives the delete.
    let page_a2 = f
        .store
        .add_page(&doc_a, &f.capture("a2.jpg", &[7]))
        .unwrap();
    let doc_b = f.doc(&batch_b);
    let page_b = f
        .store
        .add_page(&doc_b, &f.capture("b.jpg", &[2]))
        .unwrap();
    let photo_b = f
        .store
        .create_item(
            &batch_b,
            "photo",
            "2026-11-23T12:00:00-03:00",
            r#"{"title":"Mesa de trabajo"}"#,
            None,
            None,
        )
        .unwrap()
        .id;
    let orig_b = f.capture("foto-b.jpg", &[3]);
    f.store
        .register_file(&photo_b, None, "original", &orig_b, None)
        .unwrap();
    f.store
        .set_edit_state(&page_a.page_id, r#"{"quarterTurns":1}"#)
        .unwrap();
    f.store
        .set_edit_state(&page_a2.page_id, r#"{"quarterTurns":1}"#)
        .unwrap();
    f.store.set_edit_state(&doc_a, r#"{"quarterTurns":1}"#).unwrap();
    f.store
        .set_edit_state(&page_b.page_id, r#"{"quarterTurns":2}"#)
        .unwrap();
    f.store.set_edit_state(&doc_b, r#"{"quarterTurns":2}"#).unwrap();
    f.store
        .set_edit_state(&photo_b, r#"{"quarterTurns":3}"#)
        .unwrap();
    let batch_b_rows = || {
        [
            f.store.get_edit_state(&page_b.page_id).unwrap(),
            f.store.get_edit_state(&doc_b).unwrap(),
            f.store.get_edit_state(&photo_b).unwrap(),
        ]
    };
    // Deleting a page in A drops only that page's row.
    f.store.delete_page(&page_a.page_id).unwrap();
    assert_eq!(f.store.get_edit_state(&page_a.page_id).unwrap(), None);
    assert_eq!(
        f.store.get_edit_state(&page_a2.page_id).unwrap().as_deref(),
        Some(r#"{"quarterTurns":1}"#)
    );
    assert_eq!(
        f.store.get_edit_state(&doc_a).unwrap().as_deref(),
        Some(r#"{"quarterTurns":1}"#)
    );
    assert_eq!(
        batch_b_rows(),
        [
            Some(r#"{"quarterTurns":2}"#.to_string()),
            Some(r#"{"quarterTurns":2}"#.to_string()),
            Some(r#"{"quarterTurns":3}"#.to_string()),
        ]
    );
    // Deleting A's item drops A's rows, keeps B's.
    f.store.delete_item(&doc_a).unwrap();
    assert_eq!(f.store.get_edit_state(&doc_a).unwrap(), None);
    assert_eq!(
        batch_b_rows(),
        [
            Some(r#"{"quarterTurns":2}"#.to_string()),
            Some(r#"{"quarterTurns":2}"#.to_string()),
            Some(r#"{"quarterTurns":3}"#.to_string()),
        ]
    );
    // Deleting the emptied batch A purges its tombstones, keeps B's rows.
    f.store.delete_batch(&batch_a).unwrap();
    assert_eq!(
        batch_b_rows(),
        [
            Some(r#"{"quarterTurns":2}"#.to_string()),
            Some(r#"{"quarterTurns":2}"#.to_string()),
            Some(r#"{"quarterTurns":3}"#.to_string()),
        ]
    );
}

// R7c R3-006: rows commit first, files unlink after; an unlink failure
// must never fail the reset nor leave rows pointing at missing files.
//
// R7c R3-002: the read-only-dir injection below only makes the unlink
// fail for unprivileged uids — root (or CAP_DAC_OVERRIDE) sails through
// permission bits, so as root the leftover would be unlinked and the
// assertion would fail for the wrong reason. Probe that privilege
// directly (no new dependencies): if a file can be created inside a
// 0o555 dir, the injection cannot inject, and the caller must skip
// loudly — never a silent pass.
fn unlink_in_readonly_dir_succeeds() -> bool {
    use std::os::unix::fs::PermissionsExt;
    let probe = std::env::temp_dir().join(format!(
        "entropia-unlink-probe-{}-{}",
        std::process::id(),
        uuid::Uuid::new_v4()
    ));
    std::fs::create_dir_all(&probe).unwrap();
    std::fs::set_permissions(&probe, std::fs::Permissions::from_mode(0o555)).unwrap();
    let succeeds = std::fs::write(probe.join("p"), b"p").is_ok();
    let _ = std::fs::set_permissions(&probe, std::fs::Permissions::from_mode(0o755));
    let _ = std::fs::remove_dir_all(&probe);
    succeeds
}

#[test]
fn remove_page_edited_survives_unlink_failures() {
    use std::os::unix::fs::PermissionsExt;
    if unlink_in_readonly_dir_succeeds() {
        eprintln!("SKIP remove_page_edited_survives_unlink_failures: unlinking in a 0o555 dir succeeds here (root/CAP_DAC_OVERRIDE), so the read-only-dir injection cannot fail; nothing to assert");
        return;
    }
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1, 2, 3, 4])).unwrap();
    let ed = f.capture("p-edited.jpg", &[5, 6]);
    f.store.add_edited(&page.page_id, &ed, Some("bw".to_string())).unwrap();
    f.store.set_edit_state(&page.page_id, r#"{"quarterTurns":1}"#).unwrap();
    let rev = f.store.get_item(&doc).unwrap().revision;
    // Read-only files dir: the production `remove_file` call itself
    // fails, while `is_file` still sees the edited file — so the
    // unlink-error branch (`eprintln!` + ignore) is the one driven.
    // The rows must still commit and the leftover must remain.
    std::fs::set_permissions(&f.files_dir, std::fs::Permissions::from_mode(0o555)).unwrap();
    let result = f.store.remove_page_edited(&page.page_id);
    std::fs::set_permissions(&f.files_dir, std::fs::Permissions::from_mode(0o755)).unwrap();
    assert!(result.unwrap());
    let files = f.store.get_item(&doc).unwrap().pages.into_iter()
        .find(|p| p.page_id == page.page_id).unwrap().files;
    assert_eq!(files.len(), 1);
    assert_eq!(files[0].role, "original");
    assert_eq!(f.store.get_edit_state(&page.page_id).unwrap(), None);
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev + 1);
    // The orphan file on disk is safer than a row without a file.
    assert!(std::path::Path::new(&ed).exists());
}

#[test]
fn remove_photo_edited_survives_unlink_failures() {
    use std::os::unix::fs::PermissionsExt;
    if unlink_in_readonly_dir_succeeds() {
        eprintln!("SKIP remove_photo_edited_survives_unlink_failures: unlinking in a 0o555 dir succeeds here (root/CAP_DAC_OVERRIDE), so the read-only-dir injection cannot fail; nothing to assert");
        return;
    }
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let photo_id = f.store.create_item(
        &batch, "photo", "2026-11-23T12:00:00-03:00",
        r#"{"title":"Mesa de trabajo"}"#, None, None,
    ).unwrap().id;
    let orig = f.capture("foto.jpg", &[1, 2, 3]);
    f.store.register_file(&photo_id, None, "original", &orig, None).unwrap();
    let ed = f.capture("foto-edited.jpg", &[4, 5]);
    f.store.register_file(&photo_id, None, "edited", &ed, None).unwrap();
    f.store.set_edit_state(&photo_id, r#"{"quarterTurns":2}"#).unwrap();
    let rev = f.store.get_item(&photo_id).unwrap().revision;
    // Read-only files dir: the production `remove_file` call itself
    // fails, while `is_file` still sees the edited file — so the
    // unlink-error branch (`eprintln!` + ignore) is the one driven.
    std::fs::set_permissions(&f.files_dir, std::fs::Permissions::from_mode(0o555)).unwrap();
    let result = f.store.remove_photo_edited(&photo_id);
    std::fs::set_permissions(&f.files_dir, std::fs::Permissions::from_mode(0o755)).unwrap();
    assert!(result.unwrap());
    let files = f.store.get_item(&photo_id).unwrap().files;
    assert_eq!(files.len(), 1);
    assert_eq!(files[0].role, "original");
    assert_eq!(f.store.get_edit_state(&photo_id).unwrap(), None);
    assert_eq!(f.store.get_item(&photo_id).unwrap().revision, rev + 1);
    assert!(std::path::Path::new(&ed).exists());
}

#[test]
fn remove_photo_edited_restores_the_original() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let photo_id = f
        .store
        .create_item(
            &batch,
            "photo",
            "2026-11-23T12:00:00-03:00",
            r#"{"title":"Mesa de trabajo"}"#,
            None,
            None,
        )
        .unwrap()
        .id;
    let orig = f.capture("foto.jpg", &[1, 2, 3]);
    f.store
        .register_file(&photo_id, None, "original", &orig, None)
        .unwrap();
    let ed = f.capture("foto-edited.jpg", &[4, 5]);
    f.store
        .register_file(&photo_id, None, "edited", &ed, None)
        .unwrap();
    f.store.set_edit_state(&photo_id, r#"{"quarterTurns":2}"#).unwrap();
    let rev = f.store.get_item(&photo_id).unwrap().revision;

    assert!(f.store.remove_photo_edited(&photo_id).unwrap());
    let files = f.store.get_item(&photo_id).unwrap().files;
    assert_eq!(files.len(), 1);
    assert_eq!(files[0].role, "original");
    assert!(std::path::Path::new(&orig).exists());
    assert!(!std::path::Path::new(&ed).exists());
    assert_eq!(f.store.get_edit_state(&photo_id).unwrap(), None);
    assert_eq!(f.store.get_item(&photo_id).unwrap().revision, rev + 1);

    assert!(!f.store.remove_photo_edited(&photo_id).unwrap());
    assert_eq!(f.store.get_item(&photo_id).unwrap().revision, rev + 1);
}

#[test]
fn move_item_reassigns_document_with_pages_and_files_untouched() {
    let f = Fixture::new();
    let source = f.batch("caja 12");
    let target = f.batch("prensa 1923");
    let doc = f.doc(&source);
    let p1 = f.capture("p1.jpg", &[1, 2, 3, 4]);
    let p2 = f.capture("p2.jpg", &[5, 6, 7, 8]);
    let page1 = f.store.add_page(&doc, &p1).unwrap();
    f.store.add_page(&doc, &p2).unwrap();
    let ed = f.capture("p1-edited.jpg", &[9, 10]);
    f.store.add_edited(&page1.page_id, &ed, None).unwrap();
    let before = f.store.get_item(&doc).unwrap();
    let before_rel_paths: Vec<String> = before
        .pages
        .iter()
        .flat_map(|p| p.files.iter().map(|x| x.rel_path.clone()))
        .collect();
    let before_sha: Vec<String> = before
        .pages
        .iter()
        .flat_map(|p| p.files.iter().map(|x| x.sha256.clone()))
        .collect();
    let rev = before.revision;

    let moved = f.store.move_item(&doc, &target).unwrap();
    assert_eq!(moved.batch_id, target);
    assert_eq!(moved.revision, rev + 1);
    // Pages and file rows travel with the item, byte-identical on disk.
    assert_eq!(moved.pages.len(), before.pages.len());
    let after_rel_paths: Vec<String> = moved
        .pages
        .iter()
        .flat_map(|p| p.files.iter().map(|x| x.rel_path.clone()))
        .collect();
    let after_sha: Vec<String> = moved
        .pages
        .iter()
        .flat_map(|p| p.files.iter().map(|x| x.sha256.clone()))
        .collect();
    assert_eq!(after_rel_paths, before_rel_paths);
    assert_eq!(after_sha, before_sha);
    for rel in &after_rel_paths {
        assert!(f.files_dir.join(rel).is_file(), "missing on disk: {rel}");
    }
    // Batch membership follows the move.
    assert!(f.store.list_items(&source).unwrap().is_empty());
    let in_target = f.store.list_items(&target).unwrap();
    assert_eq!(in_target.len(), 1);
    assert_eq!(in_target[0].id, doc);
    assert_eq!(in_target[0].batch_id, target);
}

#[test]
fn move_item_keeps_interview_consent_markers_and_export_history() {
    let f = Fixture::new();
    let source = f.batch("barrio sur");
    let target = f.batch("entrevistas 2024");
    let iv = f.interview(&source);
    let audio = f.capture("iv.aac", &[7; 64]);
    f.store
        .register_file(&iv, None, "audio", &audio, Some(60_000))
        .unwrap();
    f.store.add_marker(&iv, 12_000, "habla del puerto").unwrap();
    f.consent_grant(&iv, 48_200);
    let zip = f.capture("exports/lote.zip", &[0; 512]);
    let rel = zip
        .strip_prefix(f.files_dir.to_str().unwrap())
        .unwrap()
        .trim_start_matches('/')
        .to_string();
    let export = f.store.record_export(&rel, "01234567", vec![iv.clone()]).unwrap();
    let rev = f.store.get_item(&iv).unwrap().revision;

    let moved = f.store.move_item(&iv, &target).unwrap();
    assert_eq!(moved.batch_id, target);
    assert_eq!(moved.revision, rev + 1);
    // Consent, markers and audio survive the move.
    let consent = moved.consent.expect("interview keeps its consent");
    assert_eq!(consent.status, "granted");
    assert_eq!(moved.markers.len(), 1);
    assert_eq!(moved.files.len(), 1);
    assert_eq!(moved.files[0].role, "audio");
    assert!(f.files_dir.join(&moved.files[0].rel_path).is_file());
    // The export record still names the item; it now lists under the target.
    let kept = f.store.get_export(&export.id).unwrap();
    assert_eq!(kept.items.len(), 1);
    assert_eq!(kept.items[0].item_id, iv);
    assert!(f.store.list_exports(&source).unwrap().is_empty());
    let listed = f.store.list_exports(&target).unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].id, export.id);
    // The bumped revision no longer matches the exported snapshot, so the
    // moved item is not a bulk-delete candidate for the old export.
    f.store.confirm_receipt(&export.id, &export.expected_receipt).unwrap();
    assert!(f.store.bulk_delete_candidates(&export.id).unwrap().is_empty());
}

#[test]
fn move_item_failures_leave_everything_untouched() {
    let f = Fixture::new();
    let source = f.batch("caja 12");
    let target = f.batch("prensa 1923");
    let doc = f.doc(&source);
    let photo = f.capture("p.jpg", &[1, 2, 3]);
    f.store.add_page(&doc, &photo).unwrap();
    let rev = f.store.get_item(&doc).unwrap().revision;

    // Unknown target batch.
    let err = f.store.move_item(&doc, "missing-batch").unwrap_err();
    assert_eq!(err, "batch not found");
    // Same batch.
    let err = f.store.move_item(&doc, &source).unwrap_err();
    assert_eq!(err, "item is already in that batch");
    // Unknown item.
    let err = f.store.move_item("missing-item", &target).unwrap_err();
    assert_eq!(err, "item not found");
    // Failed moves never touch the bytes on disk.
    assert!(f.files_dir.join("p.jpg").is_file());
    // Deleted item.
    f.store.delete_item(&doc).unwrap();
    let err = f.store.move_item(&doc, &target).unwrap_err();
    assert_eq!(err, "item is deleted");

    // Atomicity: the tombstoned item kept its batch and no extra bump
    // happened on any failed move (delete_item bumps once, moves zero).
    // (delete_item removes the item bytes from disk by design, so the
    // disk check for failed moves ran before the delete above.)
    let tombstone = f.store.get_item(&doc).unwrap();
    assert_eq!(tombstone.batch_id, source);
    assert_eq!(tombstone.revision, rev + 1);
}

#[test]
fn resolve_file_returns_absolute_path_inside_files_dir() {
    // T15 S6: the registered audio survives a lost recPath setting.
    // The resolver returns the absolute path of the registered row.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let audio = f.capture("recordings/iv.aac", &[6; 32]);
    let row = f
        .store
        .register_file(&iv, None, "audio", &audio, Some(60_000))
        .unwrap();
    let resolved = f.store.resolve_file(&iv, &row.rel_path).unwrap();
    assert_eq!(resolved, audio);
    assert!(std::path::Path::new(&resolved).is_file());
    // Read-only: the row and the bytes are untouched.
    let detail = f.store.get_item(&iv).unwrap();
    assert_eq!(detail.files.len(), 1);
    assert_eq!(detail.files[0].rel_path, row.rel_path);
}

#[test]
fn resolve_file_rejects_unknown_and_foreign_files() {
    // Unknown rel paths and rows registered to another item never resolve.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let other = f.interview(&batch);
    let audio = f.capture("recordings/iv.aac", &[6; 32]);
    let row = f
        .store
        .register_file(&iv, None, "audio", &audio, Some(60_000))
        .unwrap();
    assert!(f.store.resolve_file(&iv, "recordings/missing.aac").is_err());
    let err = f.store.resolve_file(&other, &row.rel_path).unwrap_err();
    assert!(
        err.contains("not registered"),
        "unexpected error: {err}"
    );
    assert!(f.store.resolve_file("missing-item", &row.rel_path).is_err());
}

#[test]
fn resolve_file_rejects_traversal_and_escape() {
    // Confinement reuses resolve_inside: nothing escapes the files dir.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let audio = f.capture("recordings/iv.aac", &[6; 32]);
    f.store
        .register_file(&iv, None, "audio", &audio, Some(60_000))
        .unwrap();
    assert!(f.store.resolve_file(&iv, "../outside.aac").is_err());
    assert!(f.store.resolve_file(&iv, "recordings/../../etc/passwd").is_err());
    assert!(f.store.resolve_file(&iv, "/etc/passwd").is_err());
    assert!(f.store.resolve_file(&iv, "..\\windows").is_err());
}

#[test]
fn burst_items_keep_their_own_captured_at() {
    // S6 provenance (P33): a photo burst creates one item per shot and
    // each item keeps ITS shot's capture time. The store preserves
    // distinct captured_at values verbatim (RFC 3339 with offset, per
    // spec/package-v1.md); no backfill touches pre-existing rows.
    let f = Fixture::new();
    let batch = f.batch("Prueba33");
    let shots = [
        "2026-11-26T14:28:18-03:00",
        "2026-11-26T14:28:41-03:00",
        "2026-11-26T14:30:29-03:00",
    ];
    let mut ids = Vec::new();
    for (i, shot) in shots.iter().enumerate() {
        let id = f
            .store
            .create_item(
                &batch,
                "photo",
                shot,
                &format!(r#"{{"title":"Foto {i:05}"}}"#),
                None,
                None,
            )
            .unwrap()
            .id;
        ids.push(id);
    }
    for (id, shot) in ids.iter().zip(shots.iter()) {
        let detail = f.store.get_item(id).unwrap();
        assert_eq!(&detail.captured_at, shot);
    }
    let rows = f.store.list_items(&batch).unwrap();
    assert_eq!(rows.len(), 3);
    for (row, shot) in rows.iter().zip(shots.iter()) {
        assert_eq!(&row.captured_at, shot);
    }
}

/// T32 S6 helper: pins the recording file's last write `secs_ago` seconds
/// in the past (the independent ownership fact the repair relies on).
fn set_mtime_secs_ago(path: &str, secs_ago: u64) {
    let when = std::time::SystemTime::now() - std::time::Duration::from_secs(secs_ago);
    std::fs::File::options()
        .write(true)
        .open(path)
        .unwrap()
        .set_modified(when)
        .unwrap();
}

/// RFC 3339 instant `secs_ago` seconds before now (item creation time).
fn rfc3339_secs_ago(secs_ago: i64) -> String {
    (chrono::Local::now() - chrono::Duration::seconds(secs_ago))
        .to_rfc3339_opts(chrono::SecondsFormat::Secs, false)
}

#[test]
fn repair_interview_audio_detaches_items_created_after_the_recording() {
    // T32 S6 (JD-B-001): the S22 shape. Interview 1 recorded the 0:29 file;
    // 00008 and 00009 were created AFTER its last write and adopted it.
    // Every one of them holds a claim setting (adoption wrote it too), so
    // claims prove nothing; the creation-vs-last-write fact does.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv_1 = f.interview(&batch);
    let iv_8 = f.interview(&batch);
    let iv_9 = f.interview(&batch);
    let audio = f.capture("recordings/shared.aac", &[7; 64]);
    for id in [&iv_1, &iv_8, &iv_9] {
        f.store
            .register_file(id, None, "audio", &audio, Some(29_000))
            .unwrap();
        f.store
            .set_setting(&format!("interview.recording.{id}"), &audio)
            .unwrap();
        f.store
            .set_setting(&format!("interview.join.{id}"), "1200")
            .unwrap();
    }
    f.store
        .set_created_at_for_test(&iv_1, &rfc3339_secs_ago(7_200))
        .unwrap();
    set_mtime_secs_ago(&audio, 3_600);
    // 00008/00009 keep their creation time (now): after the last write.
    let report = f.store.repair_interview_audio(&iv_8).unwrap();
    assert!(report.detached, "00008 never recorded this file");
    assert_eq!(report.kept_by.as_deref(), Some(iv_1.as_str()));
    assert!(f.store.get_item(&iv_8).unwrap().files.is_empty());
    assert!(f.store.get_item(&iv_9).unwrap().files.is_empty());
    assert_eq!(f.store.get_item(&iv_1).unwrap().files.len(), 1);
    assert!(std::path::Path::new(&audio).is_file(), "S6: never delete source audio");
    // The detached items lose only the pointers naming the shared file;
    // the owner keeps its own.
    for id in [&iv_8, &iv_9] {
        assert!(f.store.get_setting(&format!("interview.recording.{id}")).unwrap().is_none());
        assert!(f.store.get_setting(&format!("interview.join.{id}")).unwrap().is_none());
    }
    assert_eq!(
        f.store
            .get_setting(&format!("interview.recording.{iv_1}"))
            .unwrap()
            .as_deref(),
        Some(audio.as_str())
    );
    // Opening the owner afterwards is a no-op.
    let report = f.store.repair_interview_audio(&iv_1).unwrap();
    assert!(!report.detached);
    assert!(report.shared_with.is_empty());
}

#[test]
fn repair_interview_audio_never_trusts_a_claim_setting_alone() {
    // JD-A-006: a claim is not proof. Both items predate the last write
    // (either could have recorded it): nothing changes even though only
    // B holds a claim.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv_a = f.interview(&batch);
    let iv_b = f.interview(&batch);
    let audio = f.capture("recordings/shared.aac", &[7; 64]);
    f.store.register_file(&iv_a, None, "audio", &audio, Some(29_000)).unwrap();
    f.store.register_file(&iv_b, None, "audio", &audio, Some(29_000)).unwrap();
    f.store
        .set_setting(&format!("interview.recording.{iv_b}"), &audio)
        .unwrap();
    f.store
        .set_created_at_for_test(&iv_a, &rfc3339_secs_ago(7_200))
        .unwrap();
    f.store
        .set_created_at_for_test(&iv_b, &rfc3339_secs_ago(7_100))
        .unwrap();
    set_mtime_secs_ago(&audio, 3_600);
    for id in [&iv_a, &iv_b] {
        let report = f.store.repair_interview_audio(id).unwrap();
        assert!(!report.detached);
        assert!(report.kept_by.is_none());
        assert_eq!(report.shared_with.len(), 1);
    }
    assert_eq!(f.store.get_item(&iv_a).unwrap().files.len(), 1);
    assert_eq!(f.store.get_item(&iv_b).unwrap().files.len(), 1);
    assert!(std::path::Path::new(&audio).is_file());
}

#[test]
fn repair_interview_audio_keeps_rows_when_no_holder_can_be_the_owner() {
    // JD-A-007: the kept owner must hold a row. A and B both postdate the
    // last write and only C (no row) claims the file: deleting both rows
    // would orphan the bytes, so nothing changes and nobody is "kept".
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv_a = f.interview(&batch);
    let iv_b = f.interview(&batch);
    let iv_c = f.interview(&batch);
    let audio = f.capture("recordings/shared.aac", &[7; 64]);
    f.store.register_file(&iv_a, None, "audio", &audio, Some(29_000)).unwrap();
    f.store.register_file(&iv_b, None, "audio", &audio, Some(29_000)).unwrap();
    f.store
        .set_setting(&format!("interview.recording.{iv_c}"), &audio)
        .unwrap();
    set_mtime_secs_ago(&audio, 3_600);
    let report = f.store.repair_interview_audio(&iv_b).unwrap();
    assert!(!report.detached);
    assert!(report.kept_by.is_none());
    assert_eq!(report.shared_with, vec![iv_a.clone()]);
    assert_eq!(f.store.get_item(&iv_a).unwrap().files.len(), 1);
    assert_eq!(f.store.get_item(&iv_b).unwrap().files.len(), 1);
}

#[test]
fn repair_interview_audio_keeps_a_detached_items_own_interrupted_claim() {
    // JD-A-008: B's settings name B's OWN interrupted recording (not the
    // shared file). Detaching the shared row must leave them, so B can
    // still resume its surviving audio after process death.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv_a = f.interview(&batch);
    let iv_b = f.interview(&batch);
    let audio = f.capture("recordings/shared.aac", &[7; 64]);
    let own_b = f.capture("recordings/b-interrupted.aac", &[9; 64]);
    f.store.register_file(&iv_a, None, "audio", &audio, Some(29_000)).unwrap();
    f.store.register_file(&iv_b, None, "audio", &audio, Some(29_000)).unwrap();
    f.store
        .set_setting(&format!("interview.recording.{iv_b}"), &own_b)
        .unwrap();
    f.store
        .set_setting(&format!("interview.join.{iv_b}"), "4000")
        .unwrap();
    f.store
        .set_created_at_for_test(&iv_a, &rfc3339_secs_ago(7_200))
        .unwrap();
    set_mtime_secs_ago(&audio, 3_600);
    let report = f.store.repair_interview_audio(&iv_b).unwrap();
    assert!(report.detached);
    assert_eq!(
        f.store
            .get_setting(&format!("interview.recording.{iv_b}"))
            .unwrap()
            .as_deref(),
        Some(own_b.as_str())
    );
    assert_eq!(
        f.store
            .get_setting(&format!("interview.join.{iv_b}"))
            .unwrap()
            .as_deref(),
        Some("4000")
    );
    assert!(std::path::Path::new(&own_b).is_file());
}

#[test]
fn delete_item_keeps_bytes_another_item_still_references() {
    // JD-A-009 / JD-B-002: deleting the wrong duplicate must never unlink
    // the sole source recording of the other interview.
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv_a = f.interview(&batch);
    let iv_b = f.interview(&batch);
    let audio = f.capture("recordings/shared.aac", &[7; 64]);
    f.store.register_file(&iv_a, None, "audio", &audio, Some(29_000)).unwrap();
    f.store.register_file(&iv_b, None, "audio", &audio, Some(29_000)).unwrap();
    f.store.delete_item(&iv_b).unwrap();
    assert!(std::path::Path::new(&audio).is_file(), "A still references the bytes");
    let files = f.store.get_item(&iv_a).unwrap().files;
    assert_eq!(files.len(), 1);
    assert!(f.store.resolve_file(&iv_a, &files[0].rel_path).is_ok());
    // The last reference going removes the bytes as before.
    f.store.delete_item(&iv_a).unwrap();
    assert!(!std::path::Path::new(&audio).exists());
}

#[test]
fn repair_interview_audio_is_a_noop_without_audio_or_sharing() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = f.interview(&batch);
    let report = f.store.repair_interview_audio(&iv).unwrap();
    assert!(!report.detached);
    assert!(report.kept_by.is_none());
    assert!(report.shared_with.is_empty());
    let audio = f.capture("recordings/solo.aac", &[7; 64]);
    f.store
        .register_file(&iv, None, "audio", &audio, Some(5_000))
        .unwrap();
    let report = f.store.repair_interview_audio(&iv).unwrap();
    assert!(!report.detached);
    assert!(report.shared_with.is_empty());
    assert_eq!(f.store.get_item(&iv).unwrap().files.len(), 1);
}

/// T32 S6 helper: pins the file's last write to an absolute Unix second.
fn set_mtime_at(path: &str, unix_secs: u64) {
    let when = std::time::UNIX_EPOCH + std::time::Duration::from_secs(unix_secs);
    std::fs::File::options()
        .write(true)
        .open(path)
        .unwrap()
        .set_modified(when)
        .unwrap();
}

/// RFC 3339 instant for an absolute Unix second (item creation time).
fn rfc3339_at(unix_secs: i64) -> String {
    chrono::DateTime::from_timestamp(unix_secs, 0)
        .unwrap()
        .to_rfc3339_opts(chrono::SecondsFormat::Secs, false)
}

/// Owner A created well before the last write; B created `b_after_write`
/// seconds after it (A/B share the file). Returns (A, B, report-for-B, f).
fn repair_with_b_created_after_write(
    b_after_write: i64,
    a_after_write: i64,
) -> (Fixture, String, String, crate::store::models::AudioRepairReport) {
    const WRITE: i64 = 1_790_000_000;
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv_a = f.interview(&batch);
    let iv_b = f.interview(&batch);
    let audio = f.capture("recordings/shared.aac", &[7; 64]);
    f.store.register_file(&iv_a, None, "audio", &audio, Some(29_000)).unwrap();
    f.store.register_file(&iv_b, None, "audio", &audio, Some(29_000)).unwrap();
    f.store
        .set_created_at_for_test(&iv_a, &rfc3339_at(WRITE + a_after_write))
        .unwrap();
    f.store
        .set_created_at_for_test(&iv_b, &rfc3339_at(WRITE + b_after_write))
        .unwrap();
    set_mtime_at(&audio, WRITE as u64);
    let report = f.store.repair_interview_audio(&iv_b).unwrap();
    (f, iv_a, iv_b, report)
}

#[test]
fn repair_interview_audio_ignores_small_clock_corrections() {
    // JD-A-006 round 2: B created 60 s after A's last write could be a
    // backwards clock correction, not proof B never recorded: untouched.
    let (f, iv_a, iv_b, report) = repair_with_b_created_after_write(60, -3_600);
    assert!(!report.detached);
    assert!(report.kept_by.is_none());
    assert_eq!(f.store.get_item(&iv_a).unwrap().files.len(), 1);
    assert_eq!(f.store.get_item(&iv_b).unwrap().files.len(), 1);
}

#[test]
fn repair_interview_audio_margin_boundary_is_strict() {
    // Exactly mtime + 120 s is still inside the margin: untouched.
    let (f, _a, iv_b, report) = repair_with_b_created_after_write(120, -3_600);
    assert!(!report.detached);
    assert_eq!(f.store.get_item(&iv_b).unwrap().files.len(), 1);
    // One second past the margin excludes B.
    let (f, iv_a, iv_b, report) = repair_with_b_created_after_write(121, -3_600);
    assert!(report.detached);
    assert_eq!(report.kept_by.as_deref(), Some(iv_a.as_str()));
    assert!(f.store.get_item(&iv_b).unwrap().files.is_empty());
}

#[test]
fn repair_interview_audio_still_detaches_the_s22_case_three_minutes_apart() {
    let (f, iv_a, iv_b, report) = repair_with_b_created_after_write(180, -60);
    assert!(report.detached);
    assert_eq!(report.kept_by.as_deref(), Some(iv_a.as_str()));
    assert!(f.store.get_item(&iv_b).unwrap().files.is_empty());
    assert_eq!(f.store.get_item(&iv_a).unwrap().files.len(), 1);
}

#[test]
fn repair_interview_audio_never_keeps_an_owner_created_after_the_write() {
    // A (created 30 s after the write) is the only holder inside the
    // margin, but it postdates the write itself: not proven, untouched.
    let (f, iv_a, iv_b, report) = repair_with_b_created_after_write(3_600, 30);
    assert!(!report.detached);
    assert!(report.kept_by.is_none());
    assert_eq!(f.store.get_item(&iv_a).unwrap().files.len(), 1);
    assert_eq!(f.store.get_item(&iv_b).unwrap().files.len(), 1);
}

// T41 S6: OCR text lives in the additive v5 table, keyed like edit_state
// (page id for document pages, item id for photos). Phone-local: no
// revision bump; T45 S6 exports it as `recognized_text`. Swept with its
// page/item/batch.
#[test]
fn ocr_text_round_trips_without_touching_the_revision() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let orig = f.capture("p.jpg", &[1, 2, 3, 4]);
    let page = f.store.add_page(&doc, &orig).unwrap();
    let rev = f.store.get_item(&doc).unwrap().revision;

    assert!(f.store.get_ocr_text(&page.page_id).unwrap().is_none());
    f.store
        .set_ocr_text(&page.page_id, "hola mundo", "ocr", "v6-tiny-det-small-rec-1", &"a".repeat(64), None)
        .unwrap();
    let got = f.store.get_ocr_text(&page.page_id).unwrap().expect("stored");
    assert_eq!(got.target_id, page.page_id);
    assert_eq!(got.text, "hola mundo");
    assert_eq!(got.model_id, "ocr");
    assert_eq!(got.model_version, "v6-tiny-det-small-rec-1");
    assert_eq!(got.model_sha256, "a".repeat(64));
    assert!(!got.updated_at.is_empty());
    // Contract for the UI worker: serde camelCase.
    let json = serde_json::to_value(&got).unwrap();
    assert_eq!(json["targetId"], serde_json::Value::String(page.page_id.clone()));
    assert_eq!(json["modelId"], serde_json::Value::String("ocr".to_string()));
    assert_eq!(
        json["modelVersion"],
        serde_json::Value::String("v6-tiny-det-small-rec-1".to_string())
    );
    assert_eq!(json["modelSha256"], serde_json::Value::String("a".repeat(64)));
    assert!(json.get("updatedAt").and_then(|v| v.as_str()).is_some());
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev);
    // Upsert replaces the row.
    f.store
        .set_ocr_text(&page.page_id, "segundo", "ocr", "v6-tiny-det-small-rec-2", &"b".repeat(64), None)
        .unwrap();
    let got2 = f.store.get_ocr_text(&page.page_id).unwrap().expect("upserted");
    assert_eq!(got2.text, "segundo");
    assert_eq!(got2.model_version, "v6-tiny-det-small-rec-2");
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev);
    f.store.clear_ocr_text(&page.page_id).unwrap();
    assert!(f.store.get_ocr_text(&page.page_id).unwrap().is_none());
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev);
    // Clearing a missing row is a no-op success.
    f.store.clear_ocr_text(&page.page_id).unwrap();
}

#[test]
fn ocr_text_rejects_garbage() {
    let f = Fixture::new();
    assert!(f.store.set_ocr_text("", "t", "ocr", "v1", &"a".repeat(64), None).is_err());
    assert!(f.store.set_ocr_text("   ", "t", "ocr", "v1", &"a".repeat(64), None).is_err());
    assert!(f.store.set_ocr_text("pg1", "t", "", "v1", &"a".repeat(64), None).is_err());
    assert!(f.store.set_ocr_text("pg1", "t", "ocr", "", &"a".repeat(64), None).is_err());
    assert!(f.store.set_ocr_text("pg1", "t", "ocr", "v1", "", None).is_err());
    assert!(f.store.set_ocr_text("pg1", "t", "ocr", "v1", "   ", None).is_err());
    assert!(f.store.get_ocr_text("pg1").unwrap().is_none());
}

#[test]
fn delete_page_drops_its_ocr_text() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page1 = f.store.add_page(&doc, &f.capture("p1.jpg", &[1])).unwrap();
    let page2 = f.store.add_page(&doc, &f.capture("p2.jpg", &[2])).unwrap();
    f.store.set_ocr_text(&page1.page_id, "uno", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.set_ocr_text(&page2.page_id, "dos", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.delete_page(&page1.page_id).unwrap();
    assert!(f.store.get_ocr_text(&page1.page_id).unwrap().is_none());
    assert_eq!(
        f.store.get_ocr_text(&page2.page_id).unwrap().map(|o| o.text),
        Some("dos".to_string())
    );
}

#[test]
fn delete_item_drops_item_and_page_ocr_texts() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1])).unwrap();
    f.store.set_ocr_text(&page.page_id, "pagina", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.set_ocr_text(&doc, "item", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.delete_item(&doc).unwrap();
    assert!(f.store.get_ocr_text(&page.page_id).unwrap().is_none());
    assert!(f.store.get_ocr_text(&doc).unwrap().is_none());
}

#[test]
fn delete_batch_purges_ocr_texts_of_its_tombstones() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1])).unwrap();
    f.store.delete_item(&doc).unwrap();
    // A stale row as left behind by pre-T41 builds (orphaned by
    // delete_item): purging the batch must take it with the tombstone.
    f.store.set_ocr_text(&page.page_id, "pagina", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.set_ocr_text(&doc, "item", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.delete_batch(&batch).unwrap();
    assert!(f.store.get_ocr_text(&page.page_id).unwrap().is_none());
    assert!(f.store.get_ocr_text(&doc).unwrap().is_none());
}

#[test]
fn ocr_text_sweep_never_touches_other_batches() {
    let f = Fixture::new();
    let batch_a = f.batch("caja A");
    let batch_b = f.batch("caja B");
    let doc_a = f.doc(&batch_a);
    let page_a = f.store.add_page(&doc_a, &f.capture("a.jpg", &[1])).unwrap();
    let page_a2 = f.store.add_page(&doc_a, &f.capture("a2.jpg", &[7])).unwrap();
    let doc_b = f.doc(&batch_b);
    let page_b = f.store.add_page(&doc_b, &f.capture("b.jpg", &[2])).unwrap();
    let photo_b = f
        .store
        .create_item(&batch_b, "photo", "2026-11-23T12:00:00-03:00", r#"{"title":"Mesa"}"#, None, None)
        .unwrap()
        .id;
    let orig_b = f.capture("foto-b.jpg", &[3]);
    f.store.register_file(&photo_b, None, "original", &orig_b, None).unwrap();
    f.store.set_ocr_text(&page_a.page_id, "a1", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.set_ocr_text(&page_a2.page_id, "a2", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.set_ocr_text(&doc_a, "da", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.set_ocr_text(&page_b.page_id, "b1", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.set_ocr_text(&doc_b, "db", "ocr", "v1", &"a".repeat(64), None).unwrap();
    f.store.set_ocr_text(&photo_b, "pb", "ocr", "v1", &"a".repeat(64), None).unwrap();
    let batch_b_rows = || {
        [
            f.store.get_ocr_text(&page_b.page_id).unwrap().map(|o| o.text),
            f.store.get_ocr_text(&doc_b).unwrap().map(|o| o.text),
            f.store.get_ocr_text(&photo_b).unwrap().map(|o| o.text),
        ]
    };
    f.store.delete_page(&page_a.page_id).unwrap();
    assert!(f.store.get_ocr_text(&page_a.page_id).unwrap().is_none());
    assert_eq!(
        f.store.get_ocr_text(&page_a2.page_id).unwrap().map(|o| o.text),
        Some("a2".to_string())
    );
    assert_eq!(batch_b_rows(), [Some("b1".to_string()), Some("db".to_string()), Some("pb".to_string())]);
    f.store.delete_item(&doc_a).unwrap();
    assert!(f.store.get_ocr_text(&doc_a).unwrap().is_none());
    assert_eq!(batch_b_rows(), [Some("b1".to_string()), Some("db".to_string()), Some("pb".to_string())]);
    f.store.delete_batch(&batch_a).unwrap();
    assert_eq!(batch_b_rows(), [Some("b1".to_string()), Some("db".to_string()), Some("pb".to_string())]);
}

// T45 S6 (replaces D5): the phone writes saved OCR text into the export
// manifest as optional `recognized_text` {text, model_id, model_version,
// model_sha256, updated_at} (snake_case) — per page for documents, at the
// item level for photos. Absent when there is no row; empty text travels
// as "". The digest/receipt flow never sees the text.
fn read_export_manifest(cache: &std::path::Path, zip_rel: &str) -> serde_json::Value {
    use std::io::Read;
    let file = std::fs::File::open(cache.join(zip_rel)).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    let mut entry = zip.by_name("data/entropia-package.json").unwrap();
    let mut text = String::new();
    entry.read_to_string(&mut text).unwrap();
    serde_json::from_str(&text).unwrap()
}

fn zip_entry_names(cache: &std::path::Path, zip_rel: &str) -> Vec<String> {
    let file = std::fs::File::open(cache.join(zip_rel)).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    (0..zip.len())
        .map(|i| zip.by_index(i).unwrap().name().to_string())
        .collect()
}

#[test]
fn ocr_text_appears_in_the_right_page_and_photo_with_exact_provenance() {
    use crate::export::build_package;
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page1 = f.store.add_page(&doc, &f.capture("p1.jpg", &[1, 2, 3, 4])).unwrap();
    let page2 = f.store.add_page(&doc, &f.capture("p2.jpg", &[5, 6, 7, 8])).unwrap();
    assert!(f.store.get_ocr_text(&page2.page_id).unwrap().is_none());
    let photo = f
        .store
        .create_item(&batch, "photo", "2026-11-23T12:00:00-03:00", r#"{"title":"Mesa"}"#, None, None)
        .unwrap()
        .id;
    let orig = f.capture("foto.jpg", &[9, 10]);
    f.store.register_file(&photo, None, "original", &orig, None).unwrap();
    let photo_plain = f
        .store
        .create_item(&batch, "photo", "2026-11-23T12:00:00-03:00", r#"{"title":"Otra"}"#, None, None)
        .unwrap()
        .id;
    let orig2 = f.capture("foto2.jpg", &[11, 12]);
    f.store.register_file(&photo_plain, None, "original", &orig2, None).unwrap();
    let sha = "a".repeat(64);
    f.store.set_ocr_text(&page1.page_id, "hola mundo", "ocr", "v6-tiny-det-small-rec-1", &sha, None).unwrap();
    let stored = f.store.get_ocr_text(&page1.page_id).unwrap().expect("stored");
    // A stray item-level row on a document must NOT leak into the manifest:
    // documents carry text per page only (target = page id).
    f.store.set_ocr_text(&doc, "hola item", "ocr", "v1", &sha, None).unwrap();
    f.store.set_ocr_text(&photo, "texto foto", "ocr", "v6-tiny-det-small-rec-1", &sha, None).unwrap();
    let rev_doc = f.store.get_item(&doc).unwrap().revision;
    let rev_photo = f.store.get_item(&photo).unwrap().revision;
    let built = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest = read_export_manifest(&cache, &built.zip_rel);
    assert_eq!(manifest["schema_version"], serde_json::json!(1));
    let items = manifest["items"].as_array().expect("items array");
    let find = |id: &str| -> serde_json::Value {
        items.iter().find(|i| i["id"] == id).unwrap_or_else(|| panic!("missing item {id}")).clone()
    };
    let doc_m = find(&doc);
    let photo_m = find(&photo);
    let plain_m = find(&photo_plain);
    // Document: pages[0] carries the text, pages[1] has no field,
    // and the document item itself has none.
    let pages = doc_m["pages"].as_array().expect("pages");
    assert_eq!(pages.len(), 2);
    let rec1 = &pages[0]["recognized_text"];
    assert!(rec1.is_object(), "page 1 must carry recognized_text, got: {pages:?}");
    assert_eq!(rec1["text"], serde_json::json!("hola mundo"));
    assert_eq!(rec1["model_id"], serde_json::json!("ocr"));
    assert_eq!(rec1["model_version"], serde_json::json!("v6-tiny-det-small-rec-1"));
    assert_eq!(rec1["model_sha256"], serde_json::json!(sha));
    assert_eq!(rec1["updated_at"], serde_json::json!(stored.updated_at));
    assert!(pages[1].get("recognized_text").is_none(), "page 2 must have no field, got: {:?}", pages[1]);
    assert!(doc_m.get("recognized_text").is_none(), "document item must have no field, got: {doc_m}");
    // Photo: text at the item level with exact provenance.
    let stored_p = f.store.get_ocr_text(&photo).unwrap().expect("stored photo");
    let rec_p = &photo_m["recognized_text"];
    assert!(rec_p.is_object(), "photo must carry recognized_text, got: {photo_m}");
    assert_eq!(rec_p["text"], serde_json::json!("texto foto"));
    assert_eq!(rec_p["model_id"], serde_json::json!("ocr"));
    assert_eq!(rec_p["model_version"], serde_json::json!("v6-tiny-det-small-rec-1"));
    assert_eq!(rec_p["model_sha256"], serde_json::json!(sha));
    assert_eq!(rec_p["updated_at"], serde_json::json!(stored_p.updated_at));
    // Other photo without text has no field.
    assert!(plain_m.get("recognized_text").is_none(), "plain photo must have no field, got: {plain_m}");
    // No new files in the bag: only the manifest + the payload files.
    let names = zip_entry_names(&cache, &built.zip_rel);
    assert!(names.contains(&"data/entropia-package.json".to_string()));
    assert!(!names.iter().any(|n| n.starts_with("data/") && (n.contains("ocr") || n.contains("recognized") || n.ends_with(".txt"))), "no OCR files in data/, got: {names:?}");
    // Saving OCR never bumps the revision (already true, kept).
    assert_eq!(f.store.get_item(&doc).unwrap().revision, rev_doc);
    assert_eq!(f.store.get_item(&photo).unwrap().revision, rev_photo);
}

#[test]
fn ocr_empty_text_is_exported_as_empty_string() {
    use crate::export::build_package;
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1, 2, 3, 4])).unwrap();
    f.store.set_ocr_text(&page.page_id, "", "ocr", "v1", &"b".repeat(64), None).unwrap();
    let built = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest = read_export_manifest(&cache, &built.zip_rel);
    let item = manifest["items"].as_array().unwrap().iter().find(|i| i["id"] == doc).unwrap().clone();
    let rec = &item["pages"][0]["recognized_text"];
    assert!(rec.is_object(), "empty text must still export the object, got: {item}");
    assert_eq!(rec["text"], serde_json::json!(""));
}

#[test]
fn ocr_fingerprint_changes_only_when_text_exists_and_receipt_is_stable() {
    use crate::export::build_package;
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1, 2, 3, 4])).unwrap();
    let before = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest_before = read_export_manifest(&cache, &before.zip_rel);
    assert!(serde_json::to_string(&manifest_before).unwrap().find("recognized_text").is_none());
    // Saving text changes the manifest and the fingerprint, never the receipt.
    f.store.set_ocr_text(&page.page_id, "hola", "ocr", "v1", &"c".repeat(64), None).unwrap();
    let after = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest_after = read_export_manifest(&cache, &after.zip_rel);
    assert!(manifest_after["items"][0]["pages"][0].get("recognized_text").is_some());
    assert_ne!(manifest_before, manifest_after);
    assert_ne!(before.fingerprint, after.fingerprint, "fingerprint must change when text exists");
    assert_eq!(before.expected_receipt, after.expected_receipt, "ack/receipt is revision-based, OCR must not change it");
    assert_eq!(after.expected_receipt.len(), 8);
    // Clearing the row restores the exact previous manifest bytes.
    f.store.clear_ocr_text(&page.page_id).unwrap();
    let restored = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest_restored = read_export_manifest(&cache, &restored.zip_rel);
    assert_eq!(manifest_before, manifest_restored);
    assert_eq!(before.fingerprint, restored.fingerprint);
    assert_eq!(before.expected_receipt, restored.expected_receipt);
}

#[test]
fn package_without_ocr_is_byte_identical_to_before() {
    use crate::export::build_package;
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let _page = f.store.add_page(&doc, &f.capture("p.jpg", &[1, 2, 3, 4])).unwrap();
    let built = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest = read_export_manifest(&cache, &built.zip_rel);
    // No recognized_text key anywhere when no row exists.
    let flat = serde_json::to_string(&manifest).unwrap();
    assert!(!flat.contains("recognized_text"), "no OCR field without rows: {flat}");
    assert!(!flat.to_lowercase().contains("ocr"), "manifest must not mention OCR: {flat}");
    assert_eq!(manifest["schema_version"], serde_json::json!(1));
    // Deterministic: a second build is byte-identical in manifest + fingerprint.
    let again = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest_again = read_export_manifest(&cache, &again.zip_rel);
    assert_eq!(manifest, manifest_again);
    assert_eq!(built.fingerprint, again.fingerprint);
    assert_eq!(built.expected_receipt, again.expected_receipt);
    // Provisional stripping still applies without OCR.
    let prov_doc = f
        .store
        .create_item(&batch, "document", "2026-11-23T10:20:00-03:00", r#"{"title":"T","date":"2026-11-23"}"#, None, Some(r#"["date"]"#))
        .unwrap()
        .id;
    let _pp = f.store.add_page(&prov_doc, &f.capture("pp.jpg", &[7])).unwrap();
    let with_prov = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let m_prov = read_export_manifest(&cache, &with_prov.zip_rel);
    let found = m_prov["items"].as_array().unwrap().iter().find(|i| i["id"] == prov_doc).unwrap();
    assert!(found["metadata"].get("date").is_none(), "provisional date stays stripped: {found}");
    assert!(!serde_json::to_string(&m_prov).unwrap().contains("recognized_text"), "manifest without OCR rows carries no recognized_text: {m_prov}");
}

// B1 S6 conditional + atomic OCR write (RED: keep_model_id + bool).
#[test]
fn ocr_conditional_write_respects_keep_model() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1])).unwrap();
    let sha = &"a".repeat(64);
    // No row: conditional write inserts and reports true.
    assert_eq!(f.store.set_ocr_text(&page.page_id, "auto", "ocr-fast", "v1", sha, Some("ocr")).unwrap(), true);
    // Existing fast text: conditional write with keep="ocr" overwrites and reports true.
    assert_eq!(f.store.set_ocr_text(&page.page_id, "auto2", "ocr-fast", "v2", sha, Some("ocr")).unwrap(), true);
    // Manual full-model text lands.
    assert_eq!(f.store.set_ocr_text(&page.page_id, "manual", "ocr", "v9", sha, None).unwrap(), true);
    // Conditional write over an "ocr" row is a no-op and reports false.
    assert_eq!(f.store.set_ocr_text(&page.page_id, "auto3", "ocr-fast", "v3", sha, Some("ocr")).unwrap(), false);
    let kept = f.store.get_ocr_text(&page.page_id).unwrap().expect("kept");
    assert_eq!(kept.text, "manual");
    assert_eq!(kept.model_id, "ocr");
    // Unconditional write still replaces anything and reports true.
    assert_eq!(f.store.set_ocr_text(&page.page_id, "manual2", "ocr", "v10", sha, None).unwrap(), true);
    assert_eq!(f.store.get_ocr_text(&page.page_id).unwrap().map(|o| o.text), Some("manual2".to_string()));
}

// R13 S7: bulk read of OCR targets for one batch (the «Texto» chip).
// One read-only query: every page id of its document items plus every
// photo item id that has an ocr_text row. Deleted items excluded.
#[test]
fn list_ocr_targets_returns_document_pages_and_photo() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page1 = f.store.add_page(&doc, &f.capture("p1.jpg", &[1])).unwrap();
    let page2 = f.store.add_page(&doc, &f.capture("p2.jpg", &[2])).unwrap();
    let photo = f
        .store
        .create_item(&batch, "photo", "2026-11-23T12:00:00-03:00", r#"{"title":"Mesa"}"#, None, None)
        .unwrap()
        .id;
    let orig = f.capture("foto.jpg", &[3]);
    f.store.register_file(&photo, None, "original", &orig, None).unwrap();
    let plain = f
        .store
        .create_item(&batch, "photo", "2026-11-23T12:00:00-03:00", r#"{"title":"Otra"}"#, None, None)
        .unwrap()
        .id;
    let orig2 = f.capture("foto2.jpg", &[4]);
    f.store.register_file(&plain, None, "original", &orig2, None).unwrap();
    let sha = "a".repeat(64);
    f.store.set_ocr_text(&page1.page_id, "uno", "ocr", "v1", &sha, None).unwrap();
    f.store.set_ocr_text(&photo, "foto", "ocr-fast", "v1", &sha, None).unwrap();
    // A stray item-level row on a document is not a page target.
    f.store.set_ocr_text(&doc, "stray", "ocr", "v1", &sha, None).unwrap();
    let mut got = f.store.list_ocr_targets(&batch).unwrap();
    got.sort_by(|a, b| a.target_id.cmp(&b.target_id));
    let ids: Vec<&str> = got.iter().map(|t| t.target_id.as_str()).collect();
    let mut expected = vec![page1.page_id.as_str(), photo.as_str()];
    expected.sort();
    assert_eq!(ids, expected, "got: {ids:?}");
    assert!(!ids.contains(&page2.page_id.as_str()));
    assert!(!ids.contains(&plain.as_str()));
    assert!(!ids.contains(&doc.as_str()));
    // Provenance travels with each target (fast vs full).
    let by_id = |id: &str| got.iter().find(|t| t.target_id == id).unwrap().model_id.clone();
    assert_eq!(by_id(&page1.page_id), "ocr");
    assert_eq!(by_id(&photo), "ocr-fast");
    // Contract for the UI worker: serde camelCase.
    let json = serde_json::to_value(&got).unwrap();
    assert_eq!(json[0]["targetId"], serde_json::Value::String(got[0].target_id.clone()));
    assert_eq!(json[0]["modelId"], serde_json::Value::String(got[0].model_id.clone()));
}

#[test]
fn list_ocr_targets_excludes_other_batches() {
    let f = Fixture::new();
    let batch_a = f.batch("caja A");
    let batch_b = f.batch("caja B");
    let doc_a = f.doc(&batch_a);
    let page_a = f.store.add_page(&doc_a, &f.capture("a.jpg", &[1])).unwrap();
    let doc_b = f.doc(&batch_b);
    let page_b = f.store.add_page(&doc_b, &f.capture("b.jpg", &[2])).unwrap();
    let sha = "a".repeat(64);
    f.store.set_ocr_text(&page_a.page_id, "a", "ocr", "v1", &sha, None).unwrap();
    f.store.set_ocr_text(&page_b.page_id, "b", "ocr", "v1", &sha, None).unwrap();
    let got_a = f.store.list_ocr_targets(&batch_a).unwrap();
    assert_eq!(got_a.len(), 1);
    assert_eq!(got_a[0].target_id, page_a.page_id);
    let got_b = f.store.list_ocr_targets(&batch_b).unwrap();
    assert_eq!(got_b.len(), 1);
    assert_eq!(got_b[0].target_id, page_b.page_id);
}

#[test]
fn list_ocr_targets_excludes_deleted_items() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    let page = f.store.add_page(&doc, &f.capture("p.jpg", &[1])).unwrap();
    let photo = f
        .store
        .create_item(&batch, "photo", "2026-11-23T12:00:00-03:00", r#"{"title":"Mesa"}"#, None, None)
        .unwrap()
        .id;
    let orig = f.capture("foto.jpg", &[2]);
    f.store.register_file(&photo, None, "original", &orig, None).unwrap();
    let sha = "a".repeat(64);
    f.store.set_ocr_text(&page.page_id, "p", "ocr", "v1", &sha, None).unwrap();
    f.store.set_ocr_text(&photo, "f", "ocr", "v1", &sha, None).unwrap();
    assert_eq!(f.store.list_ocr_targets(&batch).unwrap().len(), 2);
    f.store.delete_item(&doc).unwrap();
    let got = f.store.list_ocr_targets(&batch).unwrap();
    assert_eq!(got.len(), 1);
    assert_eq!(got[0].target_id, photo);
    f.store.delete_item(&photo).unwrap();
    assert!(f.store.list_ocr_targets(&batch).unwrap().is_empty());
}

#[test]
fn list_ocr_targets_empty_batch_and_unknown_batch() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    assert!(f.store.list_ocr_targets(&batch).unwrap().is_empty());
    assert!(f.store.list_ocr_targets("missing-batch").is_err());
}

// T4 S5: interview transcripts live in the additive v6 table, one per
// interview item. Phone-local like OCR: no revision bump, no digest
// change; `set` replaces atomically. Swept with its item/batch.
fn transcript_segments_plain() -> Vec<super::models::TranscriptSegment> {
    vec![
        super::models::TranscriptSegment {
            start_ms: 0,
            end_ms: 1500,
            text: "hola mundo".to_string(),
            speaker: None,
        },
        super::models::TranscriptSegment {
            start_ms: 1500,
            end_ms: 3000,
            text: "segundo tramo".to_string(),
            speaker: None,
        },
    ]
}

fn transcript_segments_diarized() -> Vec<super::models::TranscriptSegment> {
    vec![
        super::models::TranscriptSegment {
            start_ms: 0,
            end_ms: 1200,
            text: "pregunta".to_string(),
            speaker: Some("1".to_string()),
        },
        super::models::TranscriptSegment {
            start_ms: 1200,
            end_ms: 2600,
            text: "respuesta".to_string(),
            speaker: Some("2".to_string()),
        },
    ]
}

fn transcript_models() -> Vec<super::models::TranscriptModel> {
    vec![super::models::TranscriptModel {
        model_id: "moonshine-tiny-es".to_string(),
        model_version: "2026.01".to_string(),
        model_sha256: "a".repeat(64),
    }]
}

fn interview_with_audio(f: &Fixture, batch: &str, duration_ms: i64) -> String {
    let iv = f.interview(batch);
    let audio = f.capture(&format!("iv-{iv}.aac"), &[1, 2, 3, 4]);
    f.store
        .register_file(&iv, None, "audio", &audio, Some(duration_ms))
        .unwrap();
    iv
}

#[test]
fn transcript_round_trips_without_touching_the_revision() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = interview_with_audio(&f, &batch, 60_000);
    let rev = f.store.get_item(&iv).unwrap().revision;
    assert!(f.store.get_transcript(&iv).unwrap().is_none());
    let saved = f
        .store
        .set_transcript(&iv, transcript_segments_plain(), transcript_models(), false)
        .unwrap();
    assert_eq!(saved.item_id, iv);
    assert_eq!(saved.segments.len(), 2);
    assert!(!saved.created_at.is_empty());
    assert!(!saved.updated_at.is_empty());
    let got = f.store.get_transcript(&iv).unwrap().expect("stored");
    assert_eq!(got.segments[0].text, "hola mundo");
    assert_eq!(got.models[0].model_id, "moonshine-tiny-es");
    assert!(!got.diarized);
    assert_eq!(f.store.get_item(&iv).unwrap().revision, rev);
    // Contract for the UI worker: serde camelCase.
    let json = serde_json::to_value(&got).unwrap();
    assert_eq!(json["itemId"], serde_json::Value::String(iv.clone()));
    assert!(json.get("createdAt").and_then(|v| v.as_str()).is_some());
    // Replace is atomic and keeps the first created_at.
    let created = got.created_at.clone();
    let saved2 = f
        .store
        .set_transcript(&iv, transcript_segments_diarized(), transcript_models(), true)
        .unwrap();
    assert_eq!(saved2.created_at, created);
    assert!(saved2.diarized);
    assert_eq!(f.store.get_item(&iv).unwrap().revision, rev);
    f.store.clear_transcript(&iv).unwrap();
    assert!(f.store.get_transcript(&iv).unwrap().is_none());
    assert_eq!(f.store.get_item(&iv).unwrap().revision, rev);
    f.store.clear_transcript(&iv).unwrap();
}

#[test]
fn transcript_rejects_non_interview_missing_item_and_missing_audio() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let doc = f.doc(&batch);
    assert!(f
        .store
        .set_transcript(&doc, transcript_segments_plain(), transcript_models(), false)
        .is_err());
    assert!(f
        .store
        .set_transcript("missing", transcript_segments_plain(), transcript_models(), false)
        .is_err());
    // Interview without audio yet cannot validate durations.
    let bare = f.interview(&batch);
    assert!(f
        .store
        .set_transcript(&bare, transcript_segments_plain(), transcript_models(), false)
        .is_err());
    assert!(f.store.get_transcript(&bare).unwrap().is_none());
}

#[test]
fn transcript_rejects_bad_segments_models_and_order() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = interview_with_audio(&f, &batch, 5_000);
    let models = transcript_models();
    // Empty segments.
    assert!(f.store.set_transcript(&iv, vec![], models.clone(), false).is_err());
    // Empty models.
    assert!(f
        .store
        .set_transcript(&iv, transcript_segments_plain(), vec![], false)
        .is_err());
    // end <= start.
    let bad = vec![super::models::TranscriptSegment {
        start_ms: 100,
        end_ms: 100,
        text: "x".to_string(),
        speaker: None,
    }];
    assert!(f.store.set_transcript(&iv, bad, models.clone(), false).is_err());
    // Negative start.
    let bad = vec![super::models::TranscriptSegment {
        start_ms: -10,
        end_ms: 100,
        text: "x".to_string(),
        speaker: None,
    }];
    assert!(f.store.set_transcript(&iv, bad, models.clone(), false).is_err());
    // Past the audio + tolerance (5 000 + 1 500).
    let bad = vec![super::models::TranscriptSegment {
        start_ms: 0,
        end_ms: 7_000,
        text: "x".to_string(),
        speaker: None,
    }];
    assert!(f.store.set_transcript(&iv, bad, models.clone(), false).is_err());
    // Within tolerance is accepted (wall-clock vs frame count).
    let ok = vec![super::models::TranscriptSegment {
        start_ms: 0,
        end_ms: 6_000,
        text: "x".to_string(),
        speaker: None,
    }];
    assert!(f.store.set_transcript(&iv, ok, models.clone(), false).is_ok());
    // Unsorted.
    let unsorted = vec![
        super::models::TranscriptSegment {
            start_ms: 1500,
            end_ms: 2000,
            text: "b".to_string(),
            speaker: None,
        },
        super::models::TranscriptSegment {
            start_ms: 0,
            end_ms: 1000,
            text: "a".to_string(),
            speaker: None,
        },
    ];
    assert!(f.store.set_transcript(&iv, unsorted, models.clone(), false).is_err());
    // Overlapping (touching at the edge is allowed).
    let overlapping = vec![
        super::models::TranscriptSegment {
            start_ms: 0,
            end_ms: 1500,
            text: "a".to_string(),
            speaker: None,
        },
        super::models::TranscriptSegment {
            start_ms: 1000,
            end_ms: 2000,
            text: "b".to_string(),
            speaker: None,
        },
    ];
    assert!(f.store.set_transcript(&iv, overlapping, models.clone(), false).is_err());
    // Empty text and bad sha.
    let bad_text = vec![super::models::TranscriptSegment {
        start_ms: 0,
        end_ms: 100,
        text: "   ".to_string(),
        speaker: None,
    }];
    assert!(f.store.set_transcript(&iv, bad_text, models.clone(), false).is_err());
    let bad_models = vec![super::models::TranscriptModel {
        model_id: "m".to_string(),
        model_version: "v".to_string(),
        model_sha256: "ZZZ".to_string(),
    }];
    assert!(f
        .store
        .set_transcript(&iv, transcript_segments_plain(), bad_models, false)
        .is_err());
    assert!(f.store.get_transcript(&iv).unwrap().is_some());
}

#[test]
fn transcript_speaker_labels_must_match_diarized() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = interview_with_audio(&f, &batch, 60_000);
    // Diarized=false with a speaker is rejected.
    assert!(f
        .store
        .set_transcript(&iv, transcript_segments_diarized(), transcript_models(), false)
        .is_err());
    // Diarized=true without speakers is rejected.
    assert!(f
        .store
        .set_transcript(&iv, transcript_segments_plain(), transcript_models(), true)
        .is_err());
    // Consistent pairs pass.
    assert!(f
        .store
        .set_transcript(&iv, transcript_segments_plain(), transcript_models(), false)
        .is_ok());
    assert!(f
        .store
        .set_transcript(&iv, transcript_segments_diarized(), transcript_models(), true)
        .is_ok());
}

#[test]
fn delete_item_drops_its_transcript() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = interview_with_audio(&f, &batch, 60_000);
    f.store
        .set_transcript(&iv, transcript_segments_plain(), transcript_models(), false)
        .unwrap();
    f.store.delete_item(&iv).unwrap();
    assert!(f.store.get_transcript(&iv).unwrap().is_none());
}

#[test]
fn delete_batch_purges_transcripts_of_its_tombstones() {
    let f = Fixture::new();
    let batch = f.batch("caja 12");
    let iv = interview_with_audio(&f, &batch, 60_000);
    f.store
        .set_transcript(&iv, transcript_segments_plain(), transcript_models(), false)
        .unwrap();
    // delete_item drops the transcript with its item.
    f.store.delete_item(&iv).unwrap();
    assert!(f.store.get_transcript(&iv).unwrap().is_none());
    // Setting on a tombstone is rejected (unlike OCR stray rows).
    assert!(f
        .store
        .set_transcript(&iv, transcript_segments_plain(), transcript_models(), false)
        .is_err());
    f.store.delete_batch(&batch).unwrap();
    assert!(f.store.get_transcript(&iv).unwrap().is_none());
}

// T4 S5/S7: the granted interview manifest carries `transcript`
// {segments, models, diarized, created_at, updated_at} (snake_case),
// absent when there is no row. Revision and receipt never move; the
// fingerprint does (manifest bytes change). `recognized_text` stays
// forbidden on interviews.
#[test]
fn transcript_appears_on_granted_interview_with_exact_provenance() {
    use crate::export::build_package;
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("caja 12");
    let iv = interview_with_audio(&f, &batch, 60_000);
    f.consent_grant(&iv, 10_000);
    let before = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest_before = read_export_manifest(&cache, &before.zip_rel);
    let item_before = manifest_before["items"].as_array().unwrap().iter().find(|i| i["id"] == iv).unwrap();
    assert!(item_before.get("transcript").is_none());
    assert!(item_before.get("recognized_text").is_none());
    f.store.set_transcript(&iv, transcript_segments_diarized(), transcript_models(), true).unwrap();
    let rev = f.store.get_item(&iv).unwrap().revision;
    let after = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    let manifest_after = read_export_manifest(&cache, &after.zip_rel);
    let item = manifest_after["items"].as_array().unwrap().iter().find(|i| i["id"] == iv).unwrap();
    let tr = &item["transcript"];
    assert!(tr.is_object(), "interview carries transcript, got: {item}");
    assert_eq!(tr["segments"][0]["start_ms"], serde_json::json!(0));
    assert_eq!(tr["segments"][0]["text"], serde_json::json!("pregunta"));
    assert_eq!(tr["segments"][0]["speaker"], serde_json::json!("1"));
    assert_eq!(tr["models"][0]["model_id"], serde_json::json!("moonshine-tiny-es"));
    assert_eq!(tr["diarized"], serde_json::json!(true));
    assert!(tr.get("created_at").and_then(|v| v.as_str()).is_some());
    assert!(tr.get("updated_at").and_then(|v| v.as_str()).is_some());
    assert!(item.get("recognized_text").is_none(), "recognized_text stays forbidden on interviews");
    assert_eq!(f.store.get_item(&iv).unwrap().revision, rev);
    assert_ne!(before.fingerprint, after.fingerprint);
    assert_eq!(before.expected_receipt, after.expected_receipt);
    f.store.clear_transcript(&iv).unwrap();
    let restored = build_package(&f.store, &batch, &cache, Some(u64::MAX)).unwrap();
    assert_eq!(manifest_before, read_export_manifest(&cache, &restored.zip_rel));
}

// T4 S7: the PC export writes `transcripción.txt` next to the interview
// audio when a transcript exists, one `[hh:mm:ss]` line per segment.
#[test]
fn transcript_pc_writes_transcripcion_txt_next_to_audio() {
    use crate::export::pc::build_pc_package;
    let f = Fixture::new();
    let cache = f._tmp.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("Lote txt");
    let iv = interview_with_audio(&f, &batch, 60_000);
    f.consent_grant(&iv, 10_000);
    let plain = interview_with_audio(&f, &batch, 60_000);
    f.consent_grant(&plain, 10_000);
    f.store.set_transcript(&iv, transcript_segments_diarized(), transcript_models(), true).unwrap();
    let built = build_pc_package(&f.store, &batch, &cache, Some(u64::MAX), "es").unwrap();
    let names = zip_entry_names(&cache, &built.zip_rel);
    let txt_name = names.iter().find(|n| n.ends_with("/transcripción.txt")).expect("transcript txt travels");
    let dir = txt_name.rsplit_once('/').unwrap().0;
    assert!(names.contains(&format!("{dir}/audio.aac")), "txt sits next to its audio");
    assert_eq!(names.iter().filter(|n| n.ends_with("/transcripción.txt")).count(), 1, "interview without transcript has no txt");
    let file = std::fs::File::open(cache.join(&built.zip_rel)).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    let mut text = String::new();
    use std::io::Read;
    zip.by_name(txt_name).unwrap().read_to_string(&mut text).unwrap();
    assert!(text.contains("Transcripción local"), "header: {text}");
    assert!(text.contains("moonshine-tiny-es 2026.01"), "models: {text}");
    assert!(text.contains("[00:00:00] Hablante 1: pregunta"), "line 1: {text}");
}
