//! Supabase backend: configuration and an authenticated REST client.
//!
//! Not wired into the data store yet. That happens after the database schema in
//! `supabase/migrations` has been reviewed and applied by the project owner.
#![allow(dead_code)]

pub mod client;
pub mod config;
pub mod invites;
#[cfg(test)]
mod live_test;
pub mod physio;
pub mod plans;
pub mod sync;
