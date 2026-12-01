//! Offline-first data store: local JSON cache + Firestore sync worker.
//!
//! Every change is applied locally and cached immediately, then queued for
//! Firestore. Pending writes survive restarts and are retried until the
//! backend accepts them. Remote data is pulled on start and every 5 minutes so
//! records captured on the phone app show up here.

pub mod firestore;

use crate::clinical::Side;
use crate::grading::SuggestedItem;
use crate::model::{GameSession, MeasurementRecord, Patient};
use crate::supabase::client::SupabaseClient;
use crate::supabase::invites::{self, ClaimStatus, Invite, NewInvite};
use crate::supabase::physio::{self, Action, Message, Notice};
use crate::supabase::plans::{self, Plan};
use crate::supabase::sync::{self, SyncItem};
use chrono::{DateTime, Utc};
use firestore::{Fields, FirestoreClient};
use serde::{Deserialize, Serialize};

/// Where a played round is on its way to the database.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum GameUpload {
    /// Played without an approved plan item: kept on this device only.
    DeviceOnly,
    Waiting,
    Uploaded,
    /// The database refused it; it stays on this device.
    Refused,
}
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};

/// A pull reads every document of all three collections, so it stays rare:
/// the free plan allows 50,000 reads a day, shared with the phone app.
const PULL_EVERY: Duration = Duration::from_secs(5 * 60);
/// Failed writes are retried on their own, much shorter, timer.
const RETRY_EVERY: Duration = Duration::from_secs(30);

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct PendingWrite {
    pub collection: String,
    pub id: String,
    pub fields: Fields,
    pub merge: bool,
    /// Queue order. An acknowledgement only clears the write it was sent for,
    /// never a newer write for the same document queued behind it.
    #[serde(default)]
    pub seq: u64,
    #[serde(skip)]
    pub in_flight: bool,
}

impl PendingWrite {
    fn is(&self, collection: &str, id: &str, seq: u64) -> bool {
        self.collection == collection && self.id == id && self.seq == seq
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct Settings {
    pub selected_patient: Option<String>,
    pub voice: bool,
    pub physio_unlock_all: bool,
    pub side: Side,
    pub reps_per_round: u32,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            selected_patient: None,
            voice: true,
            physio_unlock_all: false,
            side: Side::Right,
            reps_per_round: 8,
        }
    }
}

#[derive(Default, Serialize, Deserialize)]
struct CacheFile {
    patients: Vec<Patient>,
    records: Vec<MeasurementRecord>,
    games: Vec<GameSession>,
    pending: Vec<PendingWrite>,
    settings: Settings,
    /// Uploads waiting for Supabase; survives a restart.
    #[serde(default)]
    outbox: Vec<SyncItem>,
}

#[derive(Clone, Debug, Default)]
pub struct SyncStatus {
    pub enabled: bool,
    /// A pull is in flight; no other pull starts until it ends.
    pub loading: bool,
    pub last_pull: Option<DateTime<Utc>>,
    pub last_error: Option<String>,
}

enum Request {
    Refresh,
    Write(PendingWrite),
}

enum RemoteRequest {
    Pull,
    Act(Action),
    ProposePlan {
        patient_id: String,
        rationale: String,
        items: Vec<SuggestedItem>,
    },
    Push(Box<SyncItem>),
    CreateInvite {
        patient_id: String,
    },
    ClaimInvite {
        code: String,
    },
}

enum Event {
    Pulled {
        patients: Vec<Patient>,
        records: Vec<MeasurementRecord>,
        games: Vec<GameSession>,
    },
    Written {
        collection: String,
        id: String,
        seq: u64,
    },
    WriteFailed {
        collection: String,
        id: String,
        seq: u64,
        message: String,
    },
    PullFailed(String),
    RemotePulled {
        patients: Vec<Patient>,
        records: Vec<MeasurementRecord>,
    },
    RemotePlans(Vec<Plan>),
    RemoteGames(Vec<GameSession>),
    RemoteExtras(physio::Extras),
    ActionDone(Result<String, String>),
    PlanProposed(Result<(), String>),
    InviteCreated(Result<NewInvite, String>),
    InviteClaimed(Result<ClaimStatus, String>),
    RemotePushed {
        id: String,
    },
    RemotePushFailed {
        id: String,
        message: String,
        retryable: bool,
    },
}

pub struct DataStore {
    pub patients: Vec<Patient>,
    pub records: Vec<MeasurementRecord>,
    pub games: Vec<GameSession>,
    /// Exercise plans visible to this account (Supabase mode only).
    pub plans: Vec<Plan>,
    /// A plan proposal is being sent.
    pub plan_busy: bool,
    pub plan_error: Option<String>,
    pub messages: Vec<Message>,
    pub notices: Vec<Notice>,
    /// Patient record id to the patient's login id, needed to send a message.
    pub patient_logins: std::collections::HashMap<String, String>,
    /// Patient record id to the assigned physiotherapist's profile id.
    pub patient_physios: std::collections::HashMap<String, String>,
    /// Invitations of this physiotherapist's patients (never the codes).
    pub invites: Vec<Invite>,
    /// The code just created. Held in memory only, shown once, never saved.
    pub new_invite: Option<NewInvite>,
    pub invite_busy: bool,
    pub invite_error: Option<String>,
    /// An invitation code the patient entered is being checked.
    pub claim_busy: bool,
    pub claim_result: Option<Result<ClaimStatus, String>>,
    /// A physiotherapist action is in flight.
    pub action_busy: bool,
    /// Result of the last action: Ok(confirmation) or Err(reason).
    pub action_result: Option<Result<String, String>>,
    pub settings: Settings,
    pending: Vec<PendingWrite>,
    /// Supabase uploads not yet acknowledged, and the ones currently in flight.
    outbox: Vec<SyncItem>,
    outbox_in_flight: std::collections::HashSet<String>,
    /// Uploads the backend refused for good (policy, bad data): kept, not retried.
    outbox_rejected: std::collections::HashSet<String>,
    remote: Option<UnboundedSender<RemoteRequest>>,
    /// Sequence number for the next queued write.
    next_seq: u64,
    status: SyncStatus,
    cache_path: PathBuf,
    requests: Option<UnboundedSender<Request>>,
    events: Option<UnboundedReceiver<Event>>,
    ctx: eframe::egui::Context,
    last_pull: Instant,
    last_retry: Instant,
    cache_error: Option<String>,
    /// Problem found while loading the cache; shown for the whole session.
    cache_warning: Option<String>,
    /// The existing cache could not be read or moved aside: never overwrite it.
    save_blocked: bool,
}

pub fn data_dir() -> PathBuf {
    std::env::var_os("KINETISM_DATA_DIR")
        .map(PathBuf::from)
        .or_else(|| dirs::data_dir().map(|d| d.join("Kinetism")))
        .unwrap_or_else(|| PathBuf::from("."))
}

/// Cache file for a sync target (`None` = local only). Every target keeps its
/// own file, so writes queued offline or for a test project are never flushed
/// to the shared project on a later run.
pub fn cache_file_name(project_id: Option<&str>) -> String {
    let Some(project) = project_id else {
        return "desktop-cache-offline.json".into();
    };
    if project == firestore::DEFAULT_PROJECT_ID {
        return "desktop-cache.json".into();
    }
    let safe: String = project
        .trim()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' {
                c.to_ascii_lowercase()
            } else {
                '_'
            }
        })
        .collect();
    // Real project ids never contain '_', so this cannot clash with another project.
    let safe = if safe == "offline" {
        "_offline".to_string()
    } else {
        safe
    };
    format!("desktop-cache-{safe}.json")
}

/// Loaded cache, a warning for the status bar, and whether saving must stay off.
type LoadedCache = (CacheFile, Option<String>, bool);

/// Reads the offline cache. A cache that exists but cannot be read or parsed is
/// moved aside first, so the next save cannot overwrite unsynced records.
fn load_cache(path: &Path) -> LoadedCache {
    let problem = match std::fs::read_to_string(path) {
        Ok(text) => match serde_json::from_str::<CacheFile>(&text) {
            Ok(cache) => return (cache, None, false),
            Err(e) => e.to_string(),
        },
        Err(e) if matches!(e.kind(), ErrorKind::NotFound | ErrorKind::NotADirectory) => {
            return (CacheFile::default(), None, false);
        }
        Err(e) => e.to_string(),
    };
    let backup = path.with_extension(format!(
        "unreadable-{}.json",
        Utc::now().format("%Y%m%d-%H%M%S")
    ));
    match std::fs::rename(path, &backup) {
        Ok(()) => (
            CacheFile::default(),
            Some(format!(
                "Local cache unreadable ({problem}); it was moved to {} and the app started from Firestore data.",
                backup.display()
            )),
            false,
        ),
        Err(e) => (
            CacheFile::default(),
            Some(format!(
                "Local cache unreadable ({problem}) and could not be moved aside ({e}). Local saving is paused so it is not overwritten; close other programs using it and restart."
            )),
            true,
        ),
    }
}

impl DataStore {
    /// `project_id = None` keeps everything local (used for demos and tests).
    /// `cache_path` is normally `data_dir()` joined with [`cache_file_name`].
    pub fn open(
        runtime: &tokio::runtime::Handle,
        ctx: eframe::egui::Context,
        project_id: Option<String>,
        cache_path: PathBuf,
    ) -> Self {
        let (cache, cache_warning, save_blocked) = load_cache(&cache_path);
        let next_seq = cache.pending.iter().map(|w| w.seq).max().unwrap_or(0) + 1;
        let mut store = Self {
            patients: cache.patients,
            records: cache.records,
            games: cache.games,
            plans: Vec::new(),
            plan_busy: false,
            plan_error: None,
            messages: Vec::new(),
            notices: Vec::new(),
            patient_logins: Default::default(),
            patient_physios: Default::default(),
            invites: Vec::new(),
            new_invite: None,
            invite_busy: false,
            invite_error: None,
            claim_busy: false,
            claim_result: None,
            action_busy: false,
            action_result: None,
            settings: cache.settings,
            pending: cache.pending,
            outbox: cache.outbox,
            outbox_in_flight: Default::default(),
            outbox_rejected: Default::default(),
            remote: None,
            next_seq,
            status: SyncStatus {
                enabled: project_id.is_some(),
                ..SyncStatus::default()
            },
            cache_path,
            requests: None,
            events: None,
            ctx,
            last_pull: Instant::now(),
            last_retry: Instant::now(),
            cache_error: None,
            cache_warning,
            save_blocked,
        };
        if let Some(project) = project_id {
            let (req_tx, req_rx) = unbounded_channel();
            let (ev_tx, ev_rx) = unbounded_channel();
            runtime.spawn(worker(
                FirestoreClient::new(&project),
                req_rx,
                ev_tx,
                store.ctx.clone(),
            ));
            store.requests = Some(req_tx);
            store.events = Some(ev_rx);
            store.refresh();
            store.flush_pending();
        }
        store.sort();
        store
    }

    /// Sync with Supabase as the signed-in user instead of Firestore. The
    /// local cache and queued uploads stay on this computer until acknowledged.
    pub fn open_supabase(
        runtime: &tokio::runtime::Handle,
        ctx: eframe::egui::Context,
        client: SupabaseClient,
        cache_path: PathBuf,
    ) -> Self {
        let mut store = Self::open(runtime, ctx, None, cache_path);
        let (req_tx, req_rx) = unbounded_channel();
        let (ev_tx, ev_rx) = unbounded_channel();
        runtime.spawn(remote_worker(client, req_rx, ev_tx, store.ctx.clone()));
        store.remote = Some(req_tx);
        store.events = Some(ev_rx);
        store.status.enabled = true;
        store.refresh();
        store.flush_pending();
        store
    }

    pub fn context(&self) -> eframe::egui::Context {
        self.ctx.clone()
    }

    pub fn status(&self) -> &SyncStatus {
        &self.status
    }

    pub fn pending_count(&self) -> usize {
        self.pending.len() + self.outbox.len()
    }

    pub fn cache_error(&self) -> Option<&str> {
        self.cache_error
            .as_deref()
            .or(self.cache_warning.as_deref())
    }

    /// Pull the shared collections now, unless a pull is still running.
    pub fn refresh(&mut self) {
        if self.status.loading {
            return;
        }
        if let Some(tx) = &self.requests
            && tx.send(Request::Refresh).is_ok()
        {
            self.status.loading = true;
        }
        if let Some(tx) = &self.remote
            && tx.send(RemoteRequest::Pull).is_ok()
        {
            self.status.loading = true;
        }
        self.last_pull = Instant::now();
    }

    fn flush_outbox(&mut self) {
        let Some(tx) = &self.remote else {
            return;
        };
        for item in &self.outbox {
            let id = item.id().to_string();
            if self.outbox_rejected.contains(&id) || !self.outbox_in_flight.insert(id) {
                continue;
            }
            let _ = tx.send(RemoteRequest::Push(Box::new(item.clone())));
        }
        self.last_retry = Instant::now();
    }

    /// Queue an upload, replacing an older one for the same item.
    fn enqueue_remote(&mut self, item: SyncItem) {
        if self.remote.is_none() {
            return;
        }
        self.outbox.retain(|i| i.id() != item.id());
        self.outbox_rejected.remove(item.id());
        self.outbox.push(item);
        self.flush_outbox();
        self.save_cache();
    }

    fn flush_pending(&mut self) {
        self.flush_outbox();
        let Some(tx) = &self.requests else {
            return;
        };
        for write in self.pending.iter_mut().filter(|w| !w.in_flight) {
            write.in_flight = true;
            let _ = tx.send(Request::Write(write.clone()));
        }
        self.last_retry = Instant::now();
    }

    /// Process worker events; call once per frame.
    pub fn poll(&mut self) {
        self.poll_at(Instant::now());
    }

    fn poll_at(&mut self, now: Instant) {
        let mut changed = false;
        let mut events = Vec::new();
        if let Some(rx) = &mut self.events {
            while let Ok(event) = rx.try_recv() {
                events.push(event);
            }
        }
        for event in events {
            match event {
                Event::Pulled {
                    patients,
                    records,
                    games,
                } => {
                    self.merge_remote(patients, records, games);
                    self.status.loading = false;
                    self.status.last_pull = Some(Utc::now());
                    self.status.last_error = None;
                    changed = true;
                }
                Event::Written {
                    collection,
                    id,
                    seq,
                } => {
                    self.pending.retain(|w| !w.is(&collection, &id, seq));
                    if self.pending.is_empty() {
                        self.status.last_error = None;
                    }
                    changed = true;
                }
                Event::WriteFailed {
                    collection,
                    id,
                    seq,
                    message,
                } => {
                    if let Some(w) = self
                        .pending
                        .iter_mut()
                        .find(|w| w.is(&collection, &id, seq))
                    {
                        w.in_flight = false;
                    }
                    self.status.last_error = Some(message);
                }
                Event::PullFailed(message) => {
                    self.status.loading = false;
                    self.status.last_error = Some(message);
                }
                Event::RemotePulled { patients, records } => {
                    self.merge_supabase(patients, records);
                    self.status.loading = false;
                    self.status.last_pull = Some(Utc::now());
                    self.status.last_error = None;
                    changed = true;
                }
                Event::RemotePlans(plans) => {
                    self.plans = plans;
                }
                Event::RemoteGames(games) => {
                    self.merge_supabase_games(games);
                    changed = true;
                }
                Event::RemoteExtras(extras) => {
                    self.messages = extras.messages;
                    self.notices = extras.notices;
                    self.patient_logins = extras.logins;
                    self.patient_physios = extras.physios;
                    self.invites = extras.invites;
                }
                Event::ActionDone(result) => {
                    self.action_busy = false;
                    let done = matches!(&result, Ok(text) if !text.is_empty());
                    if result.is_err() || done {
                        self.action_result = Some(result);
                    }
                    // Show the new state straight away.
                    self.status.loading = false;
                    self.refresh();
                }
                Event::InviteCreated(result) => {
                    self.invite_busy = false;
                    match result {
                        Ok(invite) => {
                            self.invite_error = None;
                            self.new_invite = Some(invite);
                            self.status.loading = false;
                            self.refresh();
                        }
                        Err(message) => self.invite_error = Some(message),
                    }
                }
                Event::InviteClaimed(result) => {
                    self.claim_busy = false;
                    let linked = matches!(result, Ok(ClaimStatus::Linked { .. }));
                    self.claim_result = Some(result);
                    if linked {
                        // The patient record is readable now: fetch it.
                        self.status.loading = false;
                        self.refresh();
                    }
                }
                Event::PlanProposed(result) => {
                    self.plan_busy = false;
                    match result {
                        Ok(()) => {
                            self.plan_error = None;
                            self.status.loading = false;
                            self.refresh();
                        }
                        Err(message) => self.plan_error = Some(message),
                    }
                }
                Event::RemotePushed { id } => {
                    self.outbox_in_flight.remove(&id);
                    self.outbox.retain(|i| i.id() != id);
                    if self.outbox.is_empty() {
                        self.status.last_error = None;
                    }
                    changed = true;
                }
                Event::RemotePushFailed {
                    id,
                    message,
                    retryable,
                } => {
                    self.outbox_in_flight.remove(&id);
                    if !retryable {
                        self.outbox_rejected.insert(id);
                    }
                    self.status.last_error = Some(message);
                }
            }
        }
        if self.status.enabled {
            if now.saturating_duration_since(self.last_pull) >= PULL_EVERY {
                self.refresh();
            }
            if now.saturating_duration_since(self.last_retry) >= RETRY_EVERY {
                self.flush_pending();
            }
        }
        // egui only repaints on input or request: an idle window must still
        // wake up for the next timed pull or retry.
        if let Some(wait) = self.next_timer(now) {
            self.ctx.request_repaint_after(wait);
        }
        if changed {
            self.save_cache();
        }
    }

    /// Time from `now` until the next timed pull or retry, if one is waiting:
    /// none while sync is off, a pull is running (its reply wakes the window)
    /// or every queued write is in flight.
    fn next_timer(&self, now: Instant) -> Option<Duration> {
        if !self.status.enabled {
            return None;
        }
        let pull = (!self.status.loading).then_some(self.last_pull + PULL_EVERY);
        let retry = self
            .pending
            .iter()
            .any(|w| !w.in_flight)
            .then_some(self.last_retry + RETRY_EVERY)
            .or_else(|| {
                self.outbox
                    .iter()
                    .any(|i| {
                        !self.outbox_in_flight.contains(i.id())
                            && !self.outbox_rejected.contains(i.id())
                    })
                    .then_some(self.last_retry + RETRY_EVERY)
            });
        pull.into_iter()
            .chain(retry)
            .min()
            .map(|due| due.saturating_duration_since(now))
    }

    fn is_pending(&self, collection: &str, id: &str) -> bool {
        self.pending
            .iter()
            .any(|w| w.collection == collection && w.id == id)
    }

    fn merge_remote(
        &mut self,
        patients: Vec<Patient>,
        records: Vec<MeasurementRecord>,
        games: Vec<GameSession>,
    ) {
        merge(
            &mut self.patients,
            patients,
            &self.pending,
            firestore::PATIENTS,
            |p| &p.id,
        );
        merge(
            &mut self.records,
            records,
            &self.pending,
            firestore::RECORDS,
            |r| &r.id,
        );
        merge(
            &mut self.games,
            games,
            &self.pending,
            firestore::GAMES,
            |g| &g.id,
        );
        self.sort();
    }

    /// Pulled copies replace local ones, except items still waiting to upload.
    fn merge_supabase(&mut self, patients: Vec<Patient>, records: Vec<MeasurementRecord>) {
        let queued = |id: &str| self.outbox.iter().any(|i| i.id() == id);
        let keep_patients: Vec<Patient> = self
            .patients
            .iter()
            .filter(|p| queued(&p.id))
            .cloned()
            .collect();
        let keep_records: Vec<MeasurementRecord> = self
            .records
            .iter()
            .filter(|r| queued(&r.id))
            .cloned()
            .collect();
        // Names are not stored on measurements: take them from the patient.
        let mut records = records;
        for r in &mut records {
            if let Some(p) = patients.iter().find(|p| p.id == r.patient_id) {
                r.patient_name = p.name.clone();
                if let Some(arm) = p.arm {
                    r.arm = arm;
                }
            }
        }
        self.patients = patients;
        self.records = records;
        for p in keep_patients {
            match self.patients.iter_mut().find(|x| x.id == p.id) {
                Some(existing) => *existing = p,
                None => self.patients.push(p),
            }
        }
        for r in keep_records {
            match self.records.iter_mut().find(|x| x.id == r.id) {
                Some(existing) => *existing = r,
                None => self.records.push(r),
            }
        }
        self.sort();
    }

    /// Server sessions replace local ones, except rounds still waiting to upload.
    /// Local-only rounds (played without a plan, e.g. by a physiotherapist) stay.
    fn merge_supabase_games(&mut self, remote: Vec<GameSession>) {
        let keep: Vec<GameSession> = self
            .games
            .iter()
            .filter(|g| g.plan_item_id.is_none() || self.outbox.iter().any(|i| i.id() == g.id))
            .cloned()
            .collect();
        let mut games = remote;
        for g in &mut games {
            if let Some(p) = self.patients.iter().find(|p| p.id == g.patient_id) {
                g.patient_name = p.name.clone();
            }
        }
        for g in keep {
            match games.iter_mut().find(|x| x.id == g.id) {
                Some(existing) => *existing = g,
                None => games.push(g),
            }
        }
        self.games = games;
        self.sort();
    }

    fn sort(&mut self) {
        self.patients
            .sort_by_key(|p| std::cmp::Reverse(p.updated_at));
        self.records
            .sort_by_key(|r| std::cmp::Reverse(r.recorded_at));
        self.games.sort_by_key(|g| std::cmp::Reverse(g.recorded_at));
    }

    fn enqueue(&mut self, collection: &str, id: &str, fields: Fields, merge: bool) {
        // Supabase mode has its own outbox: nothing is queued for Firestore.
        if self.remote.is_some() {
            return;
        }
        self.pending
            .retain(|w| !(w.collection == collection && w.id == id));
        let seq = self.next_seq;
        self.next_seq += 1;
        self.pending.push(PendingWrite {
            collection: collection.into(),
            id: id.into(),
            fields,
            merge,
            seq,
            in_flight: false,
        });
        self.flush_pending();
        self.save_cache();
    }

    pub fn upsert_patient(&mut self, patient: Patient) {
        let fields = firestore::patient_to_fields(&patient);
        let id = patient.id.clone();
        match self.patients.iter_mut().find(|p| p.id == id) {
            Some(existing) => *existing = patient,
            None => self.patients.insert(0, patient),
        }
        self.enqueue(firestore::PATIENTS, &id, fields, true);
        if let Some(p) = self.patient(&id).cloned() {
            self.enqueue_remote(SyncItem::Patient(p));
        }
    }

    pub fn add_record(&mut self, record: MeasurementRecord) {
        let fields = firestore::record_to_fields(&record);
        let id = record.id.clone();
        self.records.retain(|r| r.id != id);
        self.records.insert(0, record.clone());
        self.enqueue(firestore::RECORDS, &id, fields, false);
        self.enqueue_remote(SyncItem::Record(record));
    }

    pub fn add_game(&mut self, game: GameSession) {
        let fields = firestore::game_to_fields(&game);
        let id = game.id.clone();
        self.games.insert(0, game.clone());
        self.enqueue(firestore::GAMES, &id, fields, false);
        // Only a round played against an approved plan item can be uploaded.
        if game.plan_item_id.is_some() {
            self.enqueue_remote(SyncItem::Game(Box::new(game)));
        }
    }

    /// Run a physiotherapist action. The database decides whether it is allowed.
    pub fn act(&mut self, action: Action) {
        let Some(tx) = &self.remote else {
            self.action_result = Some(Err("This needs the online account.".into()));
            return;
        };
        if self.action_busy {
            return;
        }
        if tx.send(RemoteRequest::Act(action)).is_ok() {
            self.action_busy = true;
            self.action_result = None;
        }
    }

    pub fn messages_for(&self, patient_id: &str) -> Vec<&Message> {
        self.messages
            .iter()
            .filter(|m| m.patient_id == patient_id)
            .collect()
    }

    /// Plans of one patient, newest first.
    pub fn plans_for(&self, patient_id: &str) -> Vec<&Plan> {
        self.plans
            .iter()
            .filter(|p| p.patient_id == patient_id)
            .collect()
    }

    /// Send a plan proposal. It needs a connection: the plan id and version
    /// come from the server, and the plan stays pending until a physiotherapist
    /// decides.
    /// Create an invitation for a patient record (physiotherapist, online).
    pub fn create_invite(&mut self, patient_id: &str) {
        let Some(tx) = &self.remote else {
            self.invite_error = Some("Invitations need the online account.".into());
            return;
        };
        if self.invite_busy {
            return;
        }
        let request = RemoteRequest::CreateInvite {
            patient_id: patient_id.into(),
        };
        if tx.send(request).is_ok() {
            self.invite_busy = true;
            self.invite_error = None;
            self.new_invite = None;
        }
    }

    /// Check an invitation code the patient typed.
    pub fn claim_invite(&mut self, code: &str) {
        let Some(tx) = &self.remote else {
            self.claim_result = Some(Err("Entering a code needs the online account.".into()));
            return;
        };
        if self.claim_busy {
            return;
        }
        let request = RemoteRequest::ClaimInvite { code: code.into() };
        if tx.send(request).is_ok() {
            self.claim_busy = true;
            self.claim_result = None;
        }
    }

    /// Forget the code shown after creating an invitation.
    pub fn dismiss_invite(&mut self) {
        self.new_invite = None;
    }

    pub fn propose_plan(&mut self, patient_id: &str, rationale: &str, items: Vec<SuggestedItem>) {
        let Some(tx) = &self.remote else {
            self.plan_error = Some("Plans need the online account.".into());
            return;
        };
        if self.plan_busy {
            return;
        }
        let request = RemoteRequest::ProposePlan {
            patient_id: patient_id.into(),
            rationale: rationale.into(),
            items,
        };
        if tx.send(request).is_ok() {
            self.plan_busy = true;
            self.plan_error = None;
        }
    }

    /// Upload state of a played round: not queued, waiting, or refused.
    pub fn game_upload(&self, game: &GameSession) -> GameUpload {
        // Without the online account nothing is ever queued for upload.
        if game.plan_item_id.is_none() || self.remote.is_none() {
            GameUpload::DeviceOnly
        } else if self.outbox_rejected.contains(&game.id) {
            GameUpload::Refused
        } else if self.outbox.iter().any(|i| i.id() == game.id) {
            GameUpload::Waiting
        } else {
            GameUpload::Uploaded
        }
    }

    pub fn is_record_pending(&self, id: &str) -> bool {
        self.is_pending(firestore::RECORDS, id) || self.outbox.iter().any(|i| i.id() == id)
    }

    pub fn save_cache(&mut self) {
        if self.save_blocked {
            return;
        }
        let cache = CacheFile {
            patients: self.patients.clone(),
            records: self.records.clone(),
            games: self.games.clone(),
            pending: self.pending.clone(),
            settings: self.settings.clone(),
            outbox: self.outbox.clone(),
        };
        let result = (|| -> std::io::Result<()> {
            if let Some(parent) = self.cache_path.parent() {
                std::fs::create_dir_all(parent)?;
            }
            let tmp = self.cache_path.with_extension("json.tmp");
            std::fs::write(&tmp, serde_json::to_vec_pretty(&cache)?)?;
            std::fs::rename(&tmp, &self.cache_path)
        })();
        self.cache_error = result
            .err()
            .map(|e| format!("Could not save the local cache: {e}"));
    }

    pub fn patient(&self, id: &str) -> Option<&Patient> {
        self.patients.iter().find(|p| p.id == id)
    }

    /// A measurement record, only if it belongs to `patient_id`.
    pub fn patient_record(&self, patient_id: &str, id: &str) -> Option<&MeasurementRecord> {
        self.records
            .iter()
            .find(|r| r.id == id && r.patient_id == patient_id)
    }

    pub fn records_for(&self, patient_id: &str) -> Vec<&MeasurementRecord> {
        self.records
            .iter()
            .filter(|r| r.patient_id == patient_id)
            .collect()
    }

    pub fn games_for(&self, patient_id: &str) -> Vec<&GameSession> {
        self.games
            .iter()
            .filter(|g| g.patient_id == patient_id)
            .collect()
    }
}

/// Pulled copies replace local ones, except items whose local write is still
/// queued (e.g. a physio grade not yet acknowledged): those win.
fn merge<T>(
    local: &mut Vec<T>,
    remote: Vec<T>,
    pending: &[PendingWrite],
    collection: &str,
    id: impl Fn(&T) -> &str,
) {
    let queued: Vec<T> = local
        .drain(..)
        .filter(|item| {
            pending
                .iter()
                .any(|w| w.collection == collection && w.id == id(item))
        })
        .collect();
    *local = remote;
    for item in queued {
        match local.iter_mut().find(|x| id(x) == id(&item)) {
            Some(existing) => *existing = item,
            None => local.push(item),
        }
    }
}

async fn worker(
    client: FirestoreClient,
    mut requests: UnboundedReceiver<Request>,
    events: UnboundedSender<Event>,
    ctx: eframe::egui::Context,
) {
    while let Some(request) = requests.recv().await {
        let event = match request {
            Request::Refresh => pull(&client).await,
            Request::Write(w) => match client
                .upsert(&w.collection, &w.id, &w.fields, w.merge)
                .await
            {
                Ok(()) => Event::Written {
                    collection: w.collection,
                    id: w.id,
                    seq: w.seq,
                },
                Err(e) => Event::WriteFailed {
                    collection: w.collection,
                    id: w.id,
                    seq: w.seq,
                    message: if e.offline {
                        format!("{} - will retry", e.message)
                    } else {
                        format!("{} - check Firestore rules", e.message)
                    },
                },
            },
        };
        if events.send(event).is_err() {
            return;
        }
        ctx.request_repaint();
    }
}

/// A readable reason. A missing function means the invitation migration has
/// not been applied to the project yet.
fn invite_error_text(e: &crate::supabase::client::SbError) -> String {
    use crate::supabase::client::ErrorKind;
    match e.kind {
        ErrorKind::NotFound => {
            "Invitations are not set up in the database yet. Ask the project administrator.".into()
        }
        _ => e.message.clone(),
    }
}

async fn remote_worker(
    client: SupabaseClient,
    mut requests: UnboundedReceiver<RemoteRequest>,
    events: UnboundedSender<Event>,
    ctx: eframe::egui::Context,
) {
    while let Some(request) = requests.recv().await {
        let mut out = Vec::new();
        match request {
            RemoteRequest::Pull => match sync::pull(&client).await {
                Ok((patients, records)) => {
                    out.push(Event::RemotePulled { patients, records });
                    match plans::pull_plans(&client).await {
                        Ok(plans) => out.push(Event::RemotePlans(plans)),
                        Err(e) => out.push(Event::PullFailed(e.message)),
                    }
                    match sync::pull_games(&client).await {
                        Ok(games) => out.push(Event::RemoteGames(games)),
                        Err(e) => out.push(Event::PullFailed(e.message)),
                    }
                    // Messages and notices are secondary: a failure here keeps the rest.
                    if let Ok(extras) = physio::pull_extras(&client).await {
                        out.push(Event::RemoteExtras(extras));
                    }
                }
                Err(e) => out.push(Event::PullFailed(e.message)),
            },
            RemoteRequest::Act(action) => out.push(Event::ActionDone(
                physio::run(&client, &action).await.map_err(|e| e.message),
            )),
            RemoteRequest::CreateInvite { patient_id } => out.push(Event::InviteCreated(
                invites::create(&client, &patient_id)
                    .await
                    .map_err(|e| invite_error_text(&e)),
            )),
            RemoteRequest::ClaimInvite { code } => out.push(Event::InviteClaimed(
                invites::claim(&client, &code)
                    .await
                    .map_err(|e| invite_error_text(&e)),
            )),
            RemoteRequest::ProposePlan {
                patient_id,
                rationale,
                items,
            } => out.push(Event::PlanProposed(
                plans::propose(&client, &patient_id, &rationale, &items)
                    .await
                    .map_err(|e| e.message),
            )),
            RemoteRequest::Push(item) => {
                let id = item.id().to_string();
                out.push(match sync::push(&client, &item).await {
                    Ok(()) => Event::RemotePushed { id },
                    Err(e) => Event::RemotePushFailed {
                        id,
                        retryable: e.is_retryable(),
                        message: if e.is_retryable() {
                            format!("{} - will retry", e.message)
                        } else {
                            e.message
                        },
                    },
                });
            }
        }
        for event in out {
            if events.send(event).is_err() {
                return;
            }
        }
        ctx.request_repaint();
    }
}

async fn pull(client: &FirestoreClient) -> Event {
    let patients = match client.list(firestore::PATIENTS).await {
        Ok(docs) => docs
            .iter()
            .map(|(id, f)| firestore::patient_from_fields(id, f))
            .collect(),
        Err(e) => return Event::PullFailed(e.message),
    };
    let records = match client.list(firestore::RECORDS).await {
        Ok(docs) => docs
            .iter()
            .map(|(id, f)| firestore::record_from_fields(id, f))
            .collect(),
        Err(e) => return Event::PullFailed(e.message),
    };
    let games = match client.list(firestore::GAMES).await {
        Ok(docs) => docs
            .iter()
            .filter_map(|(id, f)| firestore::game_from_fields(id, f))
            .collect(),
        Err(e) => return Event::PullFailed(e.message),
    };
    Event::Pulled {
        patients,
        records,
        games,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clinical::{Anthropometrics, Movement};
    use crate::model::{GameLevel, MmtSource};
    use std::path::Path;

    fn write(collection: &str, id: &str) -> PendingWrite {
        PendingWrite {
            collection: collection.into(),
            id: id.into(),
            fields: Fields::new(),
            merge: false,
            seq: 0,
            in_flight: true,
        }
    }

    #[test]
    fn queued_local_edits_win_over_pulled_copies() {
        let mut local = vec![
            ("a".to_string(), 4),
            ("b".to_string(), 1),
            ("new".to_string(), 2),
        ];
        let remote = vec![
            ("a".to_string(), 3),
            ("b".to_string(), 9),
            ("c".to_string(), 5),
        ];
        let pending = [write("X", "a"), write("X", "new"), write("Y", "b")];
        merge(&mut local, remote, &pending, "X", |item| &item.0);
        local.sort();
        assert_eq!(
            local,
            vec![
                ("a".to_string(), 4),
                ("b".to_string(), 9),
                ("c".to_string(), 5),
                ("new".to_string(), 2)
            ]
        );
    }

    /// Scratch folder under the git-ignored `target` directory.
    fn test_dir(name: &str) -> PathBuf {
        PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join("test-data")
            .join(crate::model::new_id(name))
    }

    fn runtime() -> tokio::runtime::Runtime {
        tokio::runtime::Builder::new_current_thread()
            .build()
            .expect("runtime")
    }

    /// Local-only store: no project id, so nothing ever talks to Firestore.
    fn open(dir: &Path, runtime: &tokio::runtime::Runtime) -> DataStore {
        DataStore::open(
            runtime.handle(),
            eframe::egui::Context::default(),
            None,
            dir.join("desktop-cache.json"),
        )
    }

    fn patient(id: &str, name: &str) -> Patient {
        Patient {
            id: id.into(),
            name: name.into(),
            code: "PT-101".into(),
            arm: None,
            affected_side: Some(Side::Left),
            updated_at: Some(Utc::now()),
        }
    }

    fn record(id: &str, grade: u8, recorded_at: Option<DateTime<Utc>>) -> MeasurementRecord {
        MeasurementRecord {
            id: id.into(),
            patient_id: "p1".into(),
            patient_name: "Siti".into(),
            body_part: "Shoulder".into(),
            movement: Movement::ShoulderAbduction,
            side: Some(Side::Left),
            arm: Anthropometrics::default(),
            angle_degrees: 40.0,
            peak_angle_degrees: Some(42.0),
            force_newtons: 20.0,
            torque_nm: Some(4.0),
            mmt_grade: grade,
            mmt_title: crate::clinical::mmt_title(grade).into(),
            mmt_rationale: "test".into(),
            mmt_source: MmtSource::Auto,
            auto_mmt_grade: Some(grade),
            mmt_modifier: None,
            attempt_number: 1,
            elbow_flexion_degrees: None,
            plane_degrees: None,
            recorded_at,
            source: crate::model::SOURCE_DESKTOP.into(),
        }
    }

    fn game(id: &str) -> GameSession {
        GameSession {
            id: id.into(),
            patient_id: "p1".into(),
            patient_name: "Siti".into(),
            side: Side::Left,
            level: GameLevel::AppleTrace,
            score_percent: 50.0,
            points: 100,
            stars: 0,
            reps: 3,
            clean_reps: 0,
            bombs_hit: 0,
            max_combo: 0,
            accuracy_percent: 50.0,
            completion_percent: 50.0,
            duration_seconds: 60.0,
            max_elevation_deg: 45.0,
            recorded_at: Some(Utc::now()),
            source: crate::model::SOURCE_DESKTOP.into(),
            plan_item_id: None,
            assistance_mode: None,
        }
    }

    #[test]
    fn offline_writes_are_deduplicated_and_survive_a_restart() {
        let runtime = runtime();
        let dir = test_dir("restart");
        let mut store = open(&dir, &runtime);
        assert!(
            !store.status().enabled,
            "no project id keeps the store local"
        );
        assert!(
            store.patients.is_empty() && store.cache_error().is_none(),
            "a missing cache is not an error"
        );

        let mut siti = patient("p1", "Siti");
        store.upsert_patient(siti.clone());
        siti.name = "Siti Aminah".into();
        store.upsert_patient(siti.clone());
        let yesterday = Utc::now() - chrono::Duration::days(1);
        store.add_record(record("r-old", 2, Some(yesterday)));
        store.add_record(record("r-new", 3, Some(Utc::now())));
        store.add_record(record("r-undated", 1, None));
        let mut regraded = record("r-new", 4, Some(Utc::now()));
        regraded.mmt_source = MmtSource::Physio;
        store.add_record(regraded);
        store.add_game(game("g1"));
        assert_eq!(store.patients.len(), 1, "editing a patient replaces it");
        assert_eq!(store.records.len(), 3, "re-grading replaces the record");
        assert_eq!(store.pending_count(), 5, "one queued write per document");
        assert!(store.is_record_pending("r-new") && !store.is_record_pending("r-missing"));
        let queued = store
            .pending
            .iter()
            .find(|w| w.id == "p1")
            .expect("patient write");
        assert_eq!(
            queued.fields["name"],
            firestore::string("Siti Aminah"),
            "the latest edit is what gets sent"
        );

        // Writes that were in flight when the app closed must be retried.
        store.pending.iter_mut().for_each(|w| w.in_flight = true);
        store.settings.reps_per_round = 5;
        store.save_cache();
        assert!(store.cache_error().is_none(), "{:?}", store.cache_error());

        let reopened = open(&dir, &runtime);
        assert_eq!(reopened.patients, store.patients);
        assert_eq!(reopened.settings.reps_per_round, 5);
        assert_eq!(
            reopened.pending_count(),
            5,
            "unsent writes survive a restart"
        );
        assert!(
            reopened.pending.iter().all(|w| !w.in_flight),
            "restored writes are sent again"
        );
        let ids: Vec<&str> = reopened.records.iter().map(|r| r.id.as_str()).collect();
        assert_eq!(
            ids,
            ["r-new", "r-old", "r-undated"],
            "newest first, undated last"
        );
        assert_eq!(reopened.records[0].mmt_source, MmtSource::Physio);
        assert_eq!(reopened.records_for("p1").len(), 3);
        assert!(reopened.records_for("p2").is_empty());
        assert_eq!(reopened.games_for("p1").len(), 1);
        assert_eq!(
            reopened.patient("p1").map(|p| p.name.as_str()),
            Some("Siti Aminah")
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    fn sent(requests: &mut UnboundedReceiver<Request>) -> Vec<String> {
        std::iter::from_fn(|| requests.try_recv().ok())
            .map(|r| match r {
                Request::Refresh => "refresh".to_string(),
                Request::Write(w) => w.id,
            })
            .collect()
    }

    fn deliver(events: &UnboundedSender<Event>, event: Event) {
        assert!(events.send(event).is_ok(), "the store is listening");
    }

    /// Sequence number of the queued write for record `id`.
    fn seq_of(store: &DataStore, id: &str) -> u64 {
        store
            .pending
            .iter()
            .find(|w| w.collection == firestore::RECORDS && w.id == id)
            .map(|w| w.seq)
            .expect("a queued write")
    }

    #[test]
    fn a_planned_round_is_waiting_online_and_device_only_offline() {
        let runtime = runtime();
        let dir = test_dir("game-upload");
        let mut store = open(&dir, &runtime);
        let mut planned = game("planned");
        planned.plan_item_id = Some("item".into());
        store.add_game(planned.clone());
        assert_eq!(store.game_upload(&planned), GameUpload::DeviceOnly);
        let (tx, _rx) = unbounded_channel();
        store.remote = Some(tx);
        let mut second = game("second");
        second.plan_item_id = Some("item".into());
        store.add_game(second.clone());
        assert_eq!(store.game_upload(&second), GameUpload::Waiting);
        store.outbox_rejected.insert("second".into());
        assert_eq!(store.game_upload(&second), GameUpload::Refused);
        store.outbox.clear();
        store.outbox_rejected.clear();
        assert_eq!(store.game_upload(&second), GameUpload::Uploaded);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn sync_events_retry_failed_writes_and_merge_pulled_data() {
        let runtime = runtime();
        let dir = test_dir("sync");
        let mut store = open(&dir, &runtime);
        // Stand in for the Firestore worker: capture requests, inject events.
        let (req_tx, mut requests) = unbounded_channel();
        let (events, ev_rx) = unbounded_channel();
        store.requests = Some(req_tx);
        store.events = Some(ev_rx);
        store.status.enabled = true;

        store.add_record(record("r1", 2, Some(Utc::now())));
        store.add_record(record("r2", 3, Some(Utc::now())));
        assert_eq!(
            sent(&mut requests),
            ["r1", "r2"],
            "writes are sent when queued"
        );

        let offline = "Cannot reach Firestore (timeout) - will retry";
        deliver(
            &events,
            Event::WriteFailed {
                collection: firestore::RECORDS.into(),
                id: "r1".into(),
                seq: seq_of(&store, "r1"),
                message: offline.into(),
            },
        );
        deliver(
            &events,
            Event::Written {
                collection: firestore::RECORDS.into(),
                id: "r2".into(),
                seq: seq_of(&store, "r2"),
            },
        );
        store.poll();
        assert_eq!(
            store.pending_count(),
            1,
            "the acknowledged write leaves the queue"
        );
        assert_eq!(
            store.status().last_error.as_deref(),
            Some(offline),
            "the error stays while writes are queued"
        );
        store.flush_pending();
        assert_eq!(
            sent(&mut requests),
            ["r1"],
            "only the failed write is retried"
        );

        store.poll_at(Instant::now() + PULL_EVERY + Duration::from_secs(1));
        assert_eq!(
            sent(&mut requests),
            ["refresh"],
            "the periodic refresh pulls without duplicating in-flight writes"
        );
        assert!(store.status().loading);

        let denied = "Firestore 403 PERMISSION_DENIED: Missing or insufficient permissions.";
        deliver(&events, Event::PullFailed(denied.into()));
        store.poll();
        assert!(!store.status().loading);
        assert_eq!(store.status().last_error.as_deref(), Some(denied));

        let mut remote_r1 = record("r1", 0, Some(Utc::now()));
        remote_r1.mmt_title = "remote copy".into();
        let mut phone = record("r9", 5, Some(Utc::now()));
        phone.patient_id = "p9".into();
        deliver(
            &events,
            Event::Pulled {
                patients: vec![patient("p9", "Phone patient")],
                records: vec![remote_r1, phone],
                games: Vec::new(),
            },
        );
        store.poll();
        assert!(store.status().last_pull.is_some() && !store.status().loading);
        assert!(
            store.status().last_error.is_none(),
            "a good pull clears the error"
        );
        let r1 = store.records.iter().find(|r| r.id == "r1").expect("r1");
        assert_eq!(
            r1.mmt_grade, 2,
            "a queued local edit wins over the pulled copy"
        );
        assert!(
            store.records.iter().any(|r| r.id == "r9"),
            "records from the phone appear"
        );
        assert!(
            !store.records.iter().any(|r| r.id == "r2"),
            "records that are no longer queued follow the pulled data"
        );
        assert_eq!(store.patients.len(), 1);

        deliver(
            &events,
            Event::WriteFailed {
                collection: firestore::RECORDS.into(),
                id: "r1".into(),
                seq: seq_of(&store, "r1"),
                message: offline.into(),
            },
        );
        store.poll();
        store.flush_pending();
        assert_eq!(sent(&mut requests), ["r1"]);
        deliver(
            &events,
            Event::Written {
                collection: firestore::RECORDS.into(),
                id: "r1".into(),
                seq: seq_of(&store, "r1"),
            },
        );
        store.poll();
        assert_eq!(store.pending_count(), 0);
        assert!(
            store.status().last_error.is_none(),
            "an empty queue clears the error"
        );
        let reopened = open(&dir, &runtime);
        assert_eq!(reopened.pending_count(), 0, "the drained queue was saved");
        assert!(reopened.records.iter().any(|r| r.id == "r9"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Wire a local store to a stand-in Firestore worker: requests are
    /// captured and events injected, so nothing touches the network.
    fn synced(store: &mut DataStore) -> (UnboundedReceiver<Request>, UnboundedSender<Event>) {
        let (req_tx, requests) = unbounded_channel();
        let (events, ev_rx) = unbounded_channel();
        store.requests = Some(req_tx);
        store.events = Some(ev_rx);
        store.status.enabled = true;
        (requests, events)
    }

    fn sent_writes(requests: &mut UnboundedReceiver<Request>) -> Vec<PendingWrite> {
        std::iter::from_fn(|| requests.try_recv().ok())
            .map(|r| match r {
                Request::Write(w) => w,
                Request::Refresh => panic!("no pull expected"),
            })
            .collect()
    }

    #[test]
    fn an_old_acknowledgement_never_drops_a_newer_write_for_the_same_record() {
        let runtime = runtime();
        let dir = test_dir("seq");
        let mut store = open(&dir, &runtime);
        let (mut requests, events) = synced(&mut store);
        store.add_record(record("r1", 3, Some(Utc::now())));
        let grade3 = seq_of(&store, "r1");
        let mut physio = record("r1", 4, Some(Utc::now()));
        physio.mmt_source = MmtSource::Physio;
        store.add_record(physio);
        let grade4 = seq_of(&store, "r1");
        assert!(grade4 > grade3, "every queued write gets a new number");
        let both: Vec<u64> = sent_writes(&mut requests).iter().map(|w| w.seq).collect();
        assert_eq!(
            both,
            [grade3, grade4],
            "the physio's grade 4 follows grade 3"
        );

        deliver(
            &events,
            Event::Written {
                collection: firestore::RECORDS.into(),
                id: "r1".into(),
                seq: grade3,
            },
        );
        store.poll();
        assert_eq!(
            (store.pending_count(), seq_of(&store, "r1")),
            (1, grade4),
            "saving grade 3 does not clear the queued grade 4"
        );
        store.flush_pending();
        assert!(
            sent_writes(&mut requests).is_empty(),
            "grade 4 is still in flight"
        );

        deliver(
            &events,
            Event::WriteFailed {
                collection: firestore::RECORDS.into(),
                id: "r1".into(),
                seq: grade4,
                message: "Cannot reach Firestore (timeout) - will retry".into(),
            },
        );
        store.poll();
        assert!(store.is_record_pending("r1"), "the correction stays queued");
        assert!(
            store.pending.iter().all(|w| !w.in_flight),
            "and is no longer in flight"
        );
        store.flush_pending();
        let retried = sent_writes(&mut requests);
        assert_eq!(retried.len(), 1);
        assert_eq!(
            (retried[0].seq, &retried[0].fields["mmtGrade"]),
            (grade4, &firestore::integer(4)),
            "the retry sends the physio's grade"
        );

        drop(store);
        let mut reopened = open(&dir, &runtime);
        assert_eq!(
            seq_of(&reopened, "r1"),
            grade4,
            "the number survives a restart"
        );
        reopened.add_record(record("r2", 2, None));
        assert!(
            seq_of(&reopened, "r2") > grade4,
            "numbering continues above the cached writes"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn pulls_are_rare_and_never_overlap_while_failed_writes_retry_promptly() {
        let runtime = runtime();
        let dir = test_dir("timers");
        let mut store = open(&dir, &runtime);
        let (mut requests, events) = synced(&mut store);
        let later = |d: Duration| Instant::now() + d;

        store.refresh();
        assert_eq!(sent(&mut requests), ["refresh"]);
        store.refresh();
        store.poll_at(later(PULL_EVERY * 2));
        assert!(
            sent(&mut requests).is_empty(),
            "no second pull, manual or timed, while one is running"
        );
        deliver(
            &events,
            Event::Pulled {
                patients: Vec::new(),
                records: Vec::new(),
                games: Vec::new(),
            },
        );
        store.poll();
        assert!(!store.status().loading);
        store.poll_at(later(Duration::from_secs(4 * 60)));
        assert!(
            sent(&mut requests).is_empty(),
            "the next pull waits 5 minutes"
        );

        store.add_record(record("r1", 2, Some(Utc::now())));
        assert_eq!(sent(&mut requests), ["r1"], "new writes go out at once");
        deliver(
            &events,
            Event::WriteFailed {
                collection: firestore::RECORDS.into(),
                id: "r1".into(),
                seq: seq_of(&store, "r1"),
                message: "Cannot reach Firestore (timeout) - will retry".into(),
            },
        );
        store.poll();
        assert!(sent(&mut requests).is_empty(), "no instant retry loop");
        store.poll_at(later(RETRY_EVERY + Duration::from_secs(1)));
        assert_eq!(
            sent(&mut requests),
            ["r1"],
            "failed writes are retried after 30 s, without a pull"
        );
        store.poll_at(later(PULL_EVERY + Duration::from_secs(1)));
        assert_eq!(
            sent(&mut requests),
            ["refresh"],
            "a pull every 5 minutes, without duplicating the in-flight write"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn an_idle_window_is_woken_for_the_next_pull_or_retry() {
        let runtime = runtime();
        let dir = test_dir("wake");
        let mut store = open(&dir, &runtime);
        let t0 = Instant::now();
        let at = |s: u64| t0 + Duration::from_secs(s);
        assert_eq!(store.next_timer(t0), None, "a local store never syncs");

        let (mut requests, events) = synced(&mut store);
        let wakes = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        store.ctx.set_repaint_observer({
            let wakes = wakes.clone();
            move |info| wakes.lock().expect("lock").push(info.delay)
        });
        (store.last_pull, store.last_retry) = (t0, t0);
        assert_eq!(
            store.next_timer(at(60)),
            Some(PULL_EVERY - Duration::from_secs(60)),
            "nothing to retry: the next pull"
        );
        store.status.loading = true;
        assert_eq!(
            store.next_timer(at(60)),
            None,
            "a running pull wakes the window when its reply arrives"
        );
        store.status.loading = false;

        store.add_record(record("r1", 2, None));
        assert_eq!(sent(&mut requests), ["r1"]);
        store.last_retry = t0;
        assert_eq!(
            store.next_timer(at(10)),
            Some(PULL_EVERY - Duration::from_secs(10)),
            "a write in flight is not retried"
        );
        deliver(
            &events,
            Event::WriteFailed {
                collection: firestore::RECORDS.into(),
                id: "r1".into(),
                seq: seq_of(&store, "r1"),
                message: "Cannot reach Firestore (timeout) - will retry".into(),
            },
        );
        store.poll_at(at(10));
        let retry_in = RETRY_EVERY - Duration::from_secs(10);
        assert_eq!(
            store.next_timer(at(10)),
            Some(retry_in),
            "the retry comes first"
        );
        assert_eq!(
            wakes.lock().expect("lock").last(),
            Some(&retry_in),
            "poll asks egui to repaint then, even with no input"
        );
        assert_eq!(
            store.next_timer(at(45)),
            Some(Duration::ZERO),
            "overdue: at once"
        );
        store.poll_at(at(30));
        assert_eq!(sent(&mut requests), ["r1"], "retried when due, not later");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn every_sync_target_keeps_its_own_cache_file() {
        assert_eq!(
            cache_file_name(Some(firestore::DEFAULT_PROJECT_ID)),
            "desktop-cache.json",
            "the shared project keeps the existing cache"
        );
        assert_eq!(cache_file_name(None), "desktop-cache-offline.json");
        assert_eq!(
            cache_file_name(Some("kinetism-test-1")),
            "desktop-cache-kinetism-test-1.json"
        );
        assert_eq!(
            cache_file_name(Some(" ../Ward 3\\x ")),
            "desktop-cache-___ward_3_x.json",
            "no folders or odd characters in the file name"
        );
        for project in ["offline", "OFFLINE"] {
            assert_ne!(
                cache_file_name(Some(project)),
                cache_file_name(None),
                "a project called {project} does not share the local-only cache"
            );
        }

        let runtime = runtime();
        let dir = test_dir("targets");
        let at = |project: Option<&str>| {
            DataStore::open(
                runtime.handle(),
                eframe::egui::Context::default(),
                None,
                dir.join(cache_file_name(project)),
            )
        };
        at(None).add_record(record("r-offline", 2, None));
        let shared = at(Some(firestore::DEFAULT_PROJECT_ID));
        assert!(
            shared.records.is_empty() && shared.pending_count() == 0,
            "offline records are never queued for the shared project"
        );
        assert_eq!(
            at(None).pending_count(),
            1,
            "they stay in the offline cache"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_record_is_only_found_for_its_own_patient() {
        let runtime = runtime();
        let dir = test_dir("owner");
        let mut store = open(&dir, &runtime);
        store.add_record(record("r1", 3, None));
        assert!(store.patient_record("p1", "r1").is_some());
        assert!(
            store.patient_record("p2", "r1").is_none(),
            "another patient's screen cannot show or re-grade it"
        );
        assert!(store.patient_record("p1", "r9").is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn absurd_pulled_numbers_cannot_make_the_cache_unreadable() {
        let doc = |v: serde_json::Value| v.as_object().cloned().expect("a document");
        let record = firestore::record_from_fields(
            "r-bad",
            &doc(serde_json::json!({
                "patientId": {"stringValue": "p1"},
                "bodyPart": {"stringValue": "Shoulder"},
                "bicepCircumferenceCm": {"doubleValue": 1e155},
                "forearmCircumferenceCm": {"doubleValue": "1e400"},
                "armLengthCm": {"doubleValue": -54.0},
                "angleDegrees": {"doubleValue": 1e300},
                "peakAngleDegrees": {"doubleValue": "inf"},
                "torqueNm": {"doubleValue": "-1e400"},
                "planeDegrees": {"doubleValue": "NaN"}
            })),
        );
        let numbers = [
            record.arm.bicep_cm,
            record.arm.forearm_cm,
            record.arm.arm_length_cm,
            record.angle_degrees,
            record.force_newtons,
        ];
        assert!(numbers.iter().all(|v| v.is_finite()), "{numbers:?}");
        assert_eq!(
            record.arm,
            Anthropometrics {
                bicep_cm: 28.0,
                forearm_cm: 24.0,
                arm_length_cm: 54.0
            },
            "impossible arm dimensions fall back to the phone app's defaults"
        );
        assert_eq!(
            (
                record.peak_angle_degrees,
                record.torque_nm,
                record.plane_degrees
            ),
            (None, None, None),
            "non-finite values are dropped"
        );
        let patient = firestore::patient_from_fields(
            "p1",
            &doc(serde_json::json!({
                "name": {"stringValue": "Siti"},
                "bicepCircumferenceCm": {"doubleValue": 1e155},
                "forearmCircumferenceCm": {"doubleValue": 24.0},
                "armLengthCm": {"doubleValue": 54.0}
            })),
        );
        assert_eq!(
            patient.arm.map(|a| a.bicep_cm),
            Some(1e155),
            "a patient's finite sizes are kept for Measure's form check to reject"
        );

        let cache = CacheFile {
            patients: vec![patient.clone()],
            records: vec![record.clone()],
            ..CacheFile::default()
        };
        let text = serde_json::to_string(&cache).expect("the cache serialises");
        let back: CacheFile = serde_json::from_str(&text).expect("and reads back");
        assert_eq!((back.patients, back.records), (vec![patient], vec![record]));
    }

    #[test]
    fn unreadable_or_unwritable_cache_is_reported() {
        let runtime = runtime();
        let dir = test_dir("corrupt");
        std::fs::create_dir_all(&dir).expect("scratch folder");
        std::fs::write(dir.join("desktop-cache.json"), "{ not json").expect("cache file");
        let mut store = open(&dir, &runtime);
        assert!(
            store
                .cache_error()
                .is_some_and(|e| e.starts_with("Local cache unreadable")),
            "{:?}",
            store.cache_error()
        );
        assert!(store.patients.is_empty() && store.pending_count() == 0);
        let kept = backups(&dir);
        assert_eq!(kept.len(), 1, "the corrupt cache is moved aside: {kept:?}");
        assert_eq!(
            std::fs::read_to_string(&kept[0]).expect("backup"),
            "{ not json"
        );
        store.add_record(record("r0", 3, None));
        assert!(
            store
                .cache_error()
                .is_some_and(|e| e.starts_with("Local cache unreadable")),
            "the warning stays after a successful save: {:?}",
            store.cache_error()
        );
        assert_eq!(
            std::fs::read_to_string(&kept[0]).expect("backup"),
            "{ not json",
            "saving never touches the backup"
        );
        let reopened = open(&dir, &runtime);
        assert!(
            reopened.cache_error().is_none(),
            "{:?}",
            reopened.cache_error()
        );
        assert_eq!(
            reopened.pending_count(),
            1,
            "the new cache holds the queued record"
        );

        let blocker = dir.join("not-a-folder");
        std::fs::write(&blocker, "x").expect("blocking file");
        let mut store = open(&blocker, &runtime);
        assert!(store.cache_error().is_none());
        store.add_record(record("r1", 2, None));
        assert!(
            store
                .cache_error()
                .is_some_and(|e| e.starts_with("Could not save the local cache")),
            "{:?}",
            store.cache_error()
        );
        assert_eq!(store.pending_count(), 1, "the write stays queued in memory");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Files the store moved aside because they could not be read.
    fn backups(dir: &Path) -> Vec<PathBuf> {
        std::fs::read_dir(dir)
            .map(|entries| {
                entries
                    .filter_map(|e| e.ok().map(|e| e.path()))
                    .filter(|p| {
                        p.file_name()
                            .and_then(|n| n.to_str())
                            .is_some_and(|n| n.starts_with("desktop-cache.unreadable-"))
                    })
                    .collect()
            })
            .unwrap_or_default()
    }

    #[test]
    fn a_cache_that_is_not_utf8_is_kept_not_overwritten() {
        let runtime = runtime();
        let dir = test_dir("utf16");
        std::fs::create_dir_all(&dir).expect("scratch folder");
        // Notepad's "Unicode" encoding: UTF-16 LE with a byte-order mark.
        let utf16: Vec<u8> = [0xFF, 0xFE]
            .into_iter()
            .chain(
                "{\"patients\":[]}"
                    .encode_utf16()
                    .flat_map(u16::to_le_bytes),
            )
            .collect();
        std::fs::write(dir.join("desktop-cache.json"), &utf16).expect("cache file");
        let mut store = open(&dir, &runtime);
        assert!(
            store
                .cache_error()
                .is_some_and(|e| e.starts_with("Local cache unreadable")),
            "an unreadable cache is reported, not silently dropped: {:?}",
            store.cache_error()
        );
        store.add_record(record("r1", 2, None));
        let kept = backups(&dir);
        assert_eq!(kept.len(), 1, "{kept:?}");
        assert_eq!(
            std::fs::read(&kept[0]).expect("backup"),
            utf16,
            "the original bytes survive the next save"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[cfg(windows)]
    #[test]
    fn a_locked_cache_is_never_overwritten() {
        use std::os::windows::fs::OpenOptionsExt;
        let runtime = runtime();
        let dir = test_dir("locked");
        std::fs::create_dir_all(&dir).expect("scratch folder");
        let path = dir.join("desktop-cache.json");
        let original = "{\"records\":[]}";
        std::fs::write(&path, original).expect("cache file");
        // Another program holds the file without sharing: reading and moving it fail.
        let lock = std::fs::OpenOptions::new()
            .read(true)
            .share_mode(0)
            .open(&path)
            .expect("exclusive handle");
        let mut store = open(&dir, &runtime);
        assert!(
            store
                .cache_error()
                .is_some_and(|e| e.contains("Local saving is paused")),
            "{:?}",
            store.cache_error()
        );
        store.add_record(record("r1", 2, None));
        drop(lock);
        store.add_record(record("r2", 3, None));
        assert_eq!(
            store.pending_count(),
            2,
            "records stay queued for Firestore"
        );
        assert_eq!(
            std::fs::read_to_string(&path).expect("cache"),
            original,
            "the cache is not overwritten even after the lock is released"
        );
        assert!(backups(&dir).is_empty());
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// A store wired to a stand-in Supabase worker: pushes are captured here.
    fn supabase_store(
        dir: &Path,
        runtime: &tokio::runtime::Runtime,
    ) -> (
        DataStore,
        UnboundedReceiver<RemoteRequest>,
        UnboundedSender<Event>,
    ) {
        let mut store = open(dir, runtime);
        let (req_tx, req_rx) = unbounded_channel();
        let (ev_tx, ev_rx) = unbounded_channel();
        store.remote = Some(req_tx);
        store.events = Some(ev_rx);
        store.status.enabled = true;
        (store, req_rx, ev_tx)
    }

    fn pushed_ids(rx: &mut UnboundedReceiver<RemoteRequest>) -> Vec<String> {
        let mut ids = Vec::new();
        while let Ok(RemoteRequest::Push(item)) = rx.try_recv() {
            ids.push(item.id().to_string());
        }
        ids
    }

    fn drain(rx: &mut UnboundedReceiver<RemoteRequest>) -> Vec<RemoteRequest> {
        std::iter::from_fn(|| rx.try_recv().ok()).collect()
    }

    fn invite() -> NewInvite {
        NewInvite {
            patient_id: "p1".into(),
            code: "A1B2-C3D4-E5F6-0718-293A-4B5C".into(),
            expires_at: Utc::now() + chrono::Duration::days(7),
        }
    }

    #[test]
    fn creating_an_invitation_sends_one_request_and_keeps_the_code_in_memory_only() {
        let dir = test_dir("invite-create");
        let rt = runtime();
        let (mut store, mut rx, tx) = supabase_store(&dir, &rt);
        drain(&mut rx);
        store.create_invite("p1");
        store.create_invite("p1");
        let sent = drain(&mut rx);
        assert_eq!(sent.len(), 1, "no second request while one is in flight");
        assert!(
            matches!(&sent[0], RemoteRequest::CreateInvite { patient_id } if patient_id == "p1")
        );
        assert!(store.invite_busy);

        tx.send(Event::InviteCreated(Ok(invite()))).unwrap();
        store.poll();
        assert!(!store.invite_busy);
        assert_eq!(
            store.new_invite.as_ref().map(|i| i.patient_id.as_str()),
            Some("p1")
        );
        // The code is a credential: it must never reach the cache file.
        store.save_cache();
        let cache = std::fs::read_to_string(&store.cache_path).unwrap_or_default();
        assert!(
            !cache.contains("A1B2"),
            "the invitation code was written to disk"
        );
        store.dismiss_invite();
        assert!(store.new_invite.is_none());

        tx.send(Event::InviteCreated(Err("not allowed".into())))
            .unwrap();
        store.poll();
        assert_eq!(store.invite_error.as_deref(), Some("not allowed"));
        assert!(store.new_invite.is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_linked_claim_refreshes_the_data_and_a_refused_one_does_not() {
        let dir = test_dir("invite-claim");
        let rt = runtime();
        let (mut store, mut rx, tx) = supabase_store(&dir, &rt);
        drain(&mut rx);
        store.status.loading = false;
        store.claim_invite("A1B2-C3D4-E5F6-0718-293A-4B5C");
        assert!(store.claim_busy);
        assert!(matches!(
            drain(&mut rx).as_slice(),
            [RemoteRequest::ClaimInvite { .. }]
        ));

        tx.send(Event::InviteClaimed(Ok(ClaimStatus::Invalid)))
            .unwrap();
        store.poll();
        assert!(!store.claim_busy);
        assert!(matches!(store.claim_result, Some(Ok(ClaimStatus::Invalid))));
        assert!(
            !drain(&mut rx)
                .iter()
                .any(|r| matches!(r, RemoteRequest::Pull)),
            "nothing to fetch after a refused code"
        );

        tx.send(Event::InviteClaimed(Ok(ClaimStatus::Linked {
            patient_id: "p1".into(),
        })))
        .unwrap();
        store.poll();
        assert!(
            drain(&mut rx)
                .iter()
                .any(|r| matches!(r, RemoteRequest::Pull)),
            "the patient record is fetched once linked"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn without_the_online_account_invitations_say_so_instead_of_doing_nothing() {
        let dir = test_dir("invite-offline");
        let rt = runtime();
        let mut store = open(&dir, &rt);
        store.create_invite("p1");
        assert!(store.invite_error.is_some());
        store.claim_invite("A1B2-C3D4-E5F6-0718-293A-4B5C");
        assert!(matches!(store.claim_result, Some(Err(_))));
        assert!(!store.invite_busy && !store.claim_busy);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_saved_record_is_queued_once_and_survives_a_restart_until_acknowledged() {
        let dir = test_dir("sb-outbox");
        let rt = runtime();
        let (mut store, mut rx, tx) = supabase_store(&dir, &rt);
        store.add_record(record("r1", 2, Some(Utc::now())));
        assert_eq!(pushed_ids(&mut rx), vec!["r1"]);
        assert_eq!(store.pending_count(), 1);
        store.flush_pending();
        assert!(
            pushed_ids(&mut rx).is_empty(),
            "no duplicate while in flight"
        );
        drop(store);

        let (mut store, mut rx, tx2) = supabase_store(&dir, &rt);
        assert_eq!(store.pending_count(), 1, "the upload was kept on disk");
        store.flush_pending();
        assert_eq!(pushed_ids(&mut rx), vec!["r1"], "and is sent again");
        tx2.send(Event::RemotePushed { id: "r1".into() }).unwrap();
        store.poll();
        assert_eq!(store.pending_count(), 0);
        drop(tx);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_round_played_offline_survives_a_restart_and_uploads_once_when_back_online() {
        let dir = test_dir("sb-game-offline");
        let rt = runtime();
        let (mut store, mut rx, tx) = supabase_store(&dir, &rt);
        let mut round = game("round-1");
        round.plan_item_id = Some("item".into());
        store.add_game(round.clone());
        pushed_ids(&mut rx);
        // The connection fails: the round must stay queued, not be dropped.
        tx.send(Event::RemotePushFailed {
            id: "round-1".into(),
            message: "offline - will retry".into(),
            retryable: true,
        })
        .unwrap();
        store.poll();
        assert_eq!(store.game_upload(&round), GameUpload::Waiting);
        // The app is closed and reopened while still offline.
        drop(store);
        let (mut store, mut rx, tx2) = supabase_store(&dir, &rt);
        assert_eq!(store.games.len(), 1, "the round itself is on disk");
        assert_eq!(store.game_upload(&round), GameUpload::Waiting);
        store.flush_pending();
        assert_eq!(pushed_ids(&mut rx), vec!["round-1"], "sent again");
        store.flush_pending();
        assert!(pushed_ids(&mut rx).is_empty(), "not sent twice at once");
        // The server pulls in while the round is still waiting: it is kept.
        tx2.send(Event::RemoteGames(Vec::new())).unwrap();
        store.poll();
        assert_eq!(store.games.len(), 1, "a pull never drops a waiting round");
        tx2.send(Event::RemotePushed {
            id: "round-1".into(),
        })
        .unwrap();
        store.poll();
        assert_eq!(store.game_upload(&round), GameUpload::Uploaded);
        assert_eq!(store.pending_count(), 0);
        drop(tx);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn an_upload_that_failed_offline_is_retried_but_a_refusal_is_not() {
        let dir = test_dir("sb-retry");
        let rt = runtime();
        let (mut store, mut rx, tx) = supabase_store(&dir, &rt);
        store.add_record(record("r1", 2, None));
        store.add_record(record("r2", 3, None));
        pushed_ids(&mut rx);
        tx.send(Event::RemotePushFailed {
            id: "r1".into(),
            message: "offline - will retry".into(),
            retryable: true,
        })
        .unwrap();
        tx.send(Event::RemotePushFailed {
            id: "r2".into(),
            message: "not allowed".into(),
            retryable: false,
        })
        .unwrap();
        store.poll();
        store.flush_pending();
        assert_eq!(
            pushed_ids(&mut rx),
            vec!["r1"],
            "only the offline one retries"
        );
        assert_eq!(
            store.pending_count(),
            2,
            "the refused record is kept, not dropped"
        );
        assert_eq!(store.status().last_error.as_deref(), Some("not allowed"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_pull_replaces_local_copies_but_keeps_what_is_still_waiting_to_upload() {
        let dir = test_dir("sb-merge");
        let rt = runtime();
        let (mut store, mut rx, tx) = supabase_store(&dir, &rt);
        store.records.push(record("old", 1, None));
        store.add_record(record("waiting", 2, None));
        pushed_ids(&mut rx);
        tx.send(Event::RemotePulled {
            patients: vec![patient("p1", "Siti")],
            records: vec![record("from-server", 4, Some(Utc::now()))],
        })
        .unwrap();
        store.poll();
        let mut ids: Vec<_> = store.records.iter().map(|r| r.id.as_str()).collect();
        ids.sort();
        assert_eq!(
            ids,
            vec!["from-server", "waiting"],
            "stale local copy dropped"
        );
        assert_eq!(store.patients.len(), 1);
        assert!(store.status().last_error.is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_local_only_store_never_queues_supabase_uploads() {
        let dir = test_dir("sb-local");
        let rt = runtime();
        let mut store = open(&dir, &rt);
        store.add_record(record("r1", 2, None));
        assert!(store.outbox.is_empty());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn only_a_round_played_against_a_plan_item_is_queued_for_upload() {
        let dir = test_dir("sb-games");
        let rt = runtime();
        let (mut store, mut rx, _tx) = supabase_store(&dir, &rt);
        store.add_game(game("local-only"));
        assert!(pushed_ids(&mut rx).is_empty(), "no plan item, stays local");
        assert_eq!(store.games.len(), 1);
        let mut planned = game("planned");
        planned.plan_item_id = Some("30000000-0000-0000-0000-0000000000a1".into());
        store.add_game(planned);
        assert_eq!(pushed_ids(&mut rx), vec!["planned"]);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn pulled_sessions_replace_synced_ones_but_keep_local_and_waiting_rounds() {
        let dir = test_dir("sb-games-merge");
        let rt = runtime();
        let (mut store, mut rx, tx) = supabase_store(&dir, &rt);
        store.add_game(game("local-only"));
        let mut waiting = game("waiting");
        waiting.plan_item_id = Some("30000000-0000-0000-0000-0000000000a1".into());
        store.add_game(waiting);
        let mut synced = game("old-synced");
        synced.plan_item_id = Some("30000000-0000-0000-0000-0000000000a1".into());
        store.games.push(synced);
        pushed_ids(&mut rx);
        tx.send(Event::RemoteGames(vec![game("from-server")]))
            .unwrap();
        store.poll();
        let mut ids: Vec<_> = store.games.iter().map(|g| g.id.as_str()).collect();
        ids.sort();
        assert_eq!(ids, vec!["from-server", "local-only", "waiting"]);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
