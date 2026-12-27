# ChatGPT Controller — Fabric 1.21.11

A minimal client-side proof of concept with a localhost-only HTTP bridge.

## Build
Requires Java 21 and Gradle 8.14+:
`gradle build`

The JAR is written to `build/libs/`.

## GitHub Actions
Pushing to main or manually running **Build Minecraft Mod** builds the mod. Download the JAR from the workflow run's **Artifacts** section.

## Local bridge
The mod binds only to 127.0.0.1:8765. Send the header `X-Controller-Token: change-this-local-token`.

- `GET /status` — basic player position, health and dimension.
- `POST /command` — body must be one of: forward, back, left, right, jump, stop.

Change the token in ChatGPTControllerClient.java before using this outside a local test. This proof of concept does not connect directly to ChatGPT; a separate trusted relay is required. It is not yet a full autonomous player.


Build workflow configured in GitHub Actions.


Build configuration updated for the remapping Loom plugin used by Minecraft 1.21.11.
