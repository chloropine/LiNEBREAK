mod acp;
mod cli;
mod config;
mod control;
mod files;
mod http;
mod inbox;
mod local_gateway;
mod mock;
mod pairing_qr;
mod projects;
mod push;
mod service;
mod sessions;
mod store;
mod tui;
mod update;

use anyhow::{Context, Result};
use clap::Parser;
use cli::{Cli, Command, ConfigAction};
use serde_json::json;
use std::{io::Write, path::PathBuf, process::ExitCode};
use store::{Core, Gateway};
use tokio::signal::unix::{SignalKind, signal};
use tui::{Card, Color, Output, Tone};

#[tokio::main]
async fn main() -> ExitCode {
    tracing_subscriber::fmt()
        .with_ansi(false)
        .with_writer(std::io::stderr)
        .init();
    let cli = match Cli::try_parse() {
        Ok(cli) => cli,
        Err(error) => {
            let json = std::env::args_os().any(|arg| arg == "--json");
            let output = Output::new(Color::Never, json);
            return fail(&output, &error.to_string(), 2);
        }
    };
    let output = Output::new(cli.color, cli.json);
    match run(cli, &output).await {
        Ok(code) => ExitCode::from(code),
        Err(error) => fail(&output, &error.to_string(), 1),
    }
}

fn fail(output: &Output, message: &str, code: u8) -> ExitCode {
    if output.json {
        let _ = output.json_line(&json!({"error": message, "exitCode": code}));
    } else {
        let mut card = Card::new("LiNEBREAK");
        card.line("✕ Error", Tone::Red);
        for line in message.trim_end().lines() {
            card.line(tui::clean(line), Tone::Plain);
        }
        let _ = writeln!(std::io::stderr().lock(), "{}", card.render(output));
    }
    ExitCode::from(code)
}

fn config_path(config: Option<PathBuf>) -> Result<PathBuf> {
    match config {
        Some(path) => Ok(std::path::absolute(path)?),
        None => config::default_config(),
    }
}

async fn run(cli: Cli, out: &Output) -> Result<u8> {
    let notify_cli = matches!(
        cli.command,
        Some(
            Command::Status
                | Command::Harnesses
                | Command::Pair { .. }
                | Command::Service { action: Some(_) }
                | Command::Config { action: Some(_) }
        )
    );
    let config_for_notice = cli.config.clone();
    let code = match cli.command {
        None => {
            cli::help(&[], out)?;
            0
        }
        Some(Command::Help { command }) => {
            cli::help(&command, out)?;
            0
        }
        Some(Command::Version) => {
            cli::version(out)?;
            0
        }
        Some(Command::Service { action: None }) => {
            cli::help(&["service".into()], out)?;
            0
        }
        Some(Command::Config { action: None }) => {
            cli::help(&["config".into()], out)?;
            0
        }
        Some(Command::Service {
            action: Some(action),
        }) => service::manage(action, cli.config, out).await?,
        Some(Command::Pair {
            name,
            ttl,
            qr,
            no_qr,
        }) => {
            cli::pair(out, config_path(cli.config)?, name, ttl, qr, no_qr)?;
            0
        }
        Some(Command::Status) => local_gateway::show(config_path(cli.config)?, false, out).await?,
        Some(Command::Harnesses) => {
            local_gateway::show(config_path(cli.config)?, true, out).await?
        }
        Some(Command::Update(options)) => return update::run(options, cli.config, out).await,
        Some(Command::Config {
            action: Some(ConfigAction::Check),
        }) => {
            let path = config_path(cli.config)?;
            let config = config::Config::load(&path)?;
            config.registry(&path, cli.enable_mock)?;
            let mut card = Card::new("LiNEBREAK config");
            card.line("✓ Configuration is valid", Tone::Green);
            card.field("File", tui::clean(&path.to_string_lossy()), Tone::Cyan);
            out.result(&json!({"valid":true,"path":path}), &card)?;
            0
        }
        Some(Command::Serve) => {
            serve(config_path(cli.config)?, cli.enable_mock).await?;
            0
        }
    };
    if notify_cli && code == 0 {
        update::maybe_notify_cli(config_for_notice.as_deref(), out).await;
    }
    Ok(code)
}

async fn serve(path: PathBuf, enable_mock: bool) -> Result<()> {
    let update_config = path.clone();
    let core = Core::start(path, enable_mock)?;
    let listen = core.config().server.listen;
    let gateway = Gateway::new(core);
    crate::push::start(gateway.clone())?;
    acp::probe_all(&gateway).await;
    crate::inbox::resume(&gateway).await?;
    let mut hup = signal(SignalKind::hangup())?;
    let reload = gateway.clone();
    tokio::spawn(async move {
        while hup.recv().await.is_some() {
            let _guard = reload.project_gate.lock().await;
            let result = reload.run(|c| c.reload().map_err(|_| store::BAD)).await;
            if result.is_ok() {
                acp::probe_all(&reload).await;
                tracing::info!("LiNEBREAK configuration reloaded");
            } else {
                tracing::warn!("LiNEBREAK reload rejected; previous configuration retained");
            }
        }
    });
    let listener = tokio::net::TcpListener::bind(listen)
        .await
        .context("cannot bind LiNEBREAK listener")?;
    tracing::info!(address=%listener.local_addr()?,"LiNEBREAK listening");
    update::spawn_startup_check(Some(update_config));
    let mut shutdown_rx = gateway.shutdown.subscribe();
    let mut terminate = signal(SignalKind::terminate())?;
    let shutdown = gateway.shutdown.clone();
    tokio::spawn(async move {
        if terminate.recv().await.is_some() {
            let _ = shutdown.send(true);
        }
    });
    let mut server = Box::pin(std::future::IntoFuture::into_future(
        axum::serve(listener, http::router(gateway.clone())).with_graceful_shutdown(async move {
            let _ = shutdown_rx.wait_for(|v| *v).await;
        }),
    ));
    let mut drain_rx = gateway.shutdown.subscribe();
    tokio::select! {
        res = &mut server => {
            res?;
        }
        _ = drain_rx.wait_for(|v| *v) => {
            let _ = tokio::time::timeout(std::time::Duration::from_millis(1500), &mut server).await;
        }
    }
    drop(server);
    let reexec = gateway.reexec.lock().ok().and_then(|mut slot| slot.take());
    drop(gateway);
    if let Some(executable) = reexec {
        use std::os::unix::process::CommandExt;
        tracing::info!(executable = %executable.display(), "Re-executing updated LiNEBREAK gateway");
        let err = std::process::Command::new(&executable)
            .args(std::env::args_os().skip(1))
            .exec();
        return Err(anyhow::Error::new(err).context("could not exec updated linebreak binary"));
    }
    Ok(())
}
