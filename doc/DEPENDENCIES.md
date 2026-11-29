# Dependencies and licenses

Versions as of 2026-11-28 (latest stable at the time, verified on Maven Central and npm).

## Kotlin / JVM

| Library | Version | License | Used for |
|---|---|---|---|
| Kotlin (JVM, serialization plugin) | 2.4.21 | Apache-2.0 | Language |
| kotlinx-serialization-json | 1.13.0 | Apache-2.0 | JSON for API and persistence |
| kotlinx-coroutines | 1.11.0 | Apache-2.0 | Background jobs |
| Ktor server (Netty, content negotiation, status pages, call logging) | 3.6.2 | Apache-2.0 | HTTP API and static files |
| sqlite-jdbc (xerial) | 3.54.1.0 | Apache-2.0 | Persistence |
| XZ for Java (tukaani) | 1.12 | 0BSD | LZMA decoding of Dukascopy files |
| Logback classic | 1.6.8 | EPL-1.0 / LGPL-2.1 | Logging |
| JUnit Jupiter (test) | 5.13.4 | EPL-2.0 | Tests |
| kotlin-test (test) | 2.4.21 | Apache-2.0 | Tests |
| Ktor server test host (test) | 3.6.2 | Apache-2.0 | API tests |
| TA4J core (test only) | 0.22.6 | MIT | Reference values for indicator tests |
| protobuf-java (and protoc at build time) | 4.36.2 | BSD-3-Clause | cTrader Open API messages |
| Protobuf Gradle plugin (com.google.protobuf) | 0.10.1 | BSD-3-Clause | Generates Java classes from `.proto` |
| Spotware Open API `.proto` files (vendored in `server/src/main/proto`) | upstream main | MIT (`LICENSE-spotware.txt`) | cTrader message definitions |

Build: Gradle 9.5.1 wrapper, Foojay toolchain resolver 1.0.0, daemon JVM Azul Zulu 21.

## Web

| Package | Version | License | Used for |
|---|---|---|---|
| react, react-dom | 19.3.1 | MIT | UI |
| lightweight-charts | 5.3.0 | Apache-2.0 (+ attribution to TradingView required) | Charts |
| lucide-react | 1.83.0 | ISC | Icons |
| tailwindcss, @tailwindcss/vite | 4.3.5 | MIT | Styling |
| vite | 8.4.0 | MIT | Build and dev server |
| @vitejs/plugin-react | 6.3.0 | MIT | React support for Vite |
| typescript | 7.0.2 | Apache-2.0 | Type checking |
| vitest (dev) | 5.1.2 | MIT | Unit tests |
| @playwright/test (dev) | 1.63.0 | Apache-2.0 | End-to-end tests |

### TradingView Lightweight Charts attribution

The license requires naming TradingView as the product creator and linking to
<https://www.tradingview.com/> where users see the app. YvEdge keeps the chart's
`attributionLogo` enabled and shows the notice with a link in Settings > About.

## Data

Dukascopy historical datafeed: not a software dependency; see `DATA_SOURCES.md` for terms.
cTrader Open API: a service used with the user's own application and account; see
`DATA_SOURCES.md`. Telegram Bot API: optional, with the user's own bot token.
