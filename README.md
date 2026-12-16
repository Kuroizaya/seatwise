---
title: Seatwise
emoji: 🎟️
colorFrom: yellow
colorTo: gray
sdk: docker
app_port: 8080
pinned: false
short_description: Live seat booking on the JDK, Java 21
---

# Seatwise

A full-stack seat booking app for a concert hall. Pick seats on a live map, hold them for five minutes, and book.
Every open browser sees seats change the moment someone else holds or buys them.

**Backend:** Java 21, nothing but the JDK (`com.sun.net.httpserver`, virtual threads, `java.time`).
**Frontend:** plain HTML, CSS and JavaScript, served by the same Java process.
**Tests:** 14 automated tests, run with the JDK alone.

The shows, the hall and the seeded box-office sales are invented. No payment is taken.

## What it does

- **Live seat map.** Three price tiers, aisles and a stage. Seats are free, held or sold.
- **Holds that expire.** A hold reserves up to 8 seats for 5 minutes. A timer on the server releases expired holds, and the page counts down from the server's clock rather than the browser's.
- **No double booking.** Every change to a show's seats happens under one lock per show, so a hold is all-or-nothing. One test starts 64 threads racing for the same seat, over 20 rounds, and checks that exactly one wins each round.
- **Live updates.** Server-Sent Events push the new seat map to every open page. If a seat you picked is taken by someone else, it leaves your selection and you are told.
- **Box office view.** Seats sold, revenue, occupancy, sales by tier, live viewer count and the latest online bookings. Names are shortened there because the demo page is public.
- **Closing the tab gives the seats back** instead of locking them for five minutes.

## Run it

You need a JDK, version 21 or newer.

```sh
./build.sh          # compile and run the tests
./build.sh run      # start on http://127.0.0.1:8090
```

On Windows:

```powershell
.\build.ps1
.\build.ps1 run
```

Settings come from environment variables: `PORT` (default 8090), `HOST` (default 127.0.0.1), `HOLD_SECONDS` (default 300) and `STATIC_DIR` (default `out/static`).

## Deploy

`Dockerfile` builds the app, runs the tests during the build, and runs it as a non-root user on a JRE image.
The live demo runs on Back4app Containers, which builds that Dockerfile. `render.yaml` deploys the same image as a web service on Render, and the block at the top of this README configures it for Hugging Face Spaces.

State is kept in memory, so bookings reset when the server restarts. A real deployment would store holds and orders in a database such as PostgreSQL, with a unique constraint on (show, seat) as a second guard against double booking.

## API

| Method | Path | What it does |
|---|---|---|
| GET | `/api/shows` | Line-up with seats left and the lowest price |
| GET | `/api/shows/{id}` | Layout, prices and the current seat map |
| GET | `/api/shows/{id}/stream` | Live seat map (Server-Sent Events) |
| POST | `/api/shows/{id}/holds` | `{"seats":"D3,D4"}`: hold seats, all or nothing (409 if any is taken) |
| DELETE | `/api/holds/{holdId}` | Release a hold |
| POST | `/api/holds/{holdId}/checkout` | `{"name":"..."}`: book the held seats (410 if the hold expired) |
| GET | `/api/shows/{id}/stats` | Box office figures |

Money is in centimes (integers), so totals never pick up rounding errors.

## Limits on purpose

- A client can make 40 booking requests a minute.
- At most 500 active holds and 300 live connections across the server.
- Request bodies are capped at 4 KB, and static files cannot be read outside their folder.

## Project layout

```
src/main/java/dev/haytame/seatwise/
  Show.java        hall layout, tiers, seat state
  BoxOffice.java   booking rules: holds, expiry, checkout, stats
  SseHub.java      live connections
  ApiServer.java   HTTP API and static files
  Main.java        configuration and the demo line-up
src/main/resources/static/   the web app
src/test/java/.../SeatwiseTests.java
```
