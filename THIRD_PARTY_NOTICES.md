# Third-Party Notices and License Audit

This repository is published under the proprietary **All Rights Reserved**
license in [LICENSE](LICENSE) for its original code and original assets.

The table below records the third-party components used by the project, their
licenses, and how they are used. Copies of the applicable license texts and
notices are stored in `third-party/`. Nothing in this repository grants rights
to third-party material beyond the rights granted by its own license.

## Components used at runtime (bundled into the built JAR)

| Component | Version | License | Copyright / notices | Files |
|---|---|---|---|---|
| Ktor Server (core, Netty, WebSockets) and Ktor Client (core, CIO, WebSockets) | 3.3.3 | Apache License 2.0 | JetBrains s.r.o.; shaded and relocated in the built JAR | `third-party/Ktor-LICENSE.txt`, `third-party/Apache-2.0.txt` |
| Netty (including native epoll/kqueue transports) | 4.2.7.Final | Apache License 2.0 | The Netty Project; includes the Netty `NOTICE.txt`; shaded and relocated in the built JAR | `third-party/Netty-NOTICE.txt`, `third-party/Apache-2.0.txt` |
| kotlinx.coroutines | 1.10.2 | Apache License 2.0 | JetBrains s.r.o. and Kotlin Programming Language contributors; shaded and relocated in the built JAR | `third-party/Coroutines-LICENSE.txt`, `third-party/Apache-2.0.txt` |
| Bouncy Castle (`bcpkix-jdk18on`, with `bcprov-jdk18on` and `bcutil-jdk18on`) | 1.80 | Bouncy Castle Licence (MIT-style) | Copyright (c) 2000-2024 The Legion of the Bouncy Castle Inc.; shaded and relocated in the built JAR | `third-party/BouncyCastle-LICENSE.md` |
| SLF4J API and SLF4J Simple | 2.0.17 | MIT License | Copyright (c) 2004-2022 QOS.ch Sarl; shaded and relocated in the built JAR | `third-party/SLF4J-LICENSE.txt` |
| Jetty ALPN API | 1.1.3.v20160715 | Dual Apache License 2.0 / Eclipse Public License 1.0; distributed under Apache 2.0 | Eclipse Jetty Project (Mort Bay Consulting Pty. Ltd.); transitive dependency of `ktor-server-netty`; shaded in the built JAR | `third-party/Apache-2.0.txt`, `third-party/Jetty-ALPN-parent-21.pom` |
| Kotlin standard library | 2.2.21 | Apache License 2.0 | JetBrains s.r.o. and Kotlin Programming Language contributors; shaded in the built JAR | `third-party/Kotlin-LICENSE.txt`, `third-party/Apache-2.0.txt` |

The build relocates Ktor, Netty, kotlinx, Bouncy Castle, and SLF4J classes so
the plugin does not conflict with libraries provided by Paper. License files,
this notice, and the Netty `NOTICE.txt` are also placed under `META-INF/` in
the built JAR by the build configuration.

## Static website assets

| Component | Version | License | Copyright / notices | Files |
|---|---|---|---|---|
| Bootstrap CSS (`bootstrap.min.css`) and JavaScript bundle (`bootstrap.bundle.min.js`) | 5.3.3 | MIT License | Copyright (c) 2011-2024 The Bootstrap Authors; copyright and license headers are preserved in the files | `third-party/Bootstrap-LICENSE.txt` |
| `web/assets/images/logo.svg` | project asset | All Rights Reserved (original project asset) | Original geometric SVG created for this project; no third-party source is required | `LICENSE` |

## Compile-time and test-only dependencies (not bundled in the built JAR)

| Component | Version | License | Use | Files |
|---|---|---|---|---|
| Paper API | 1.21.11-R0.1-SNAPSHOT | GPL-3.0 with MIT-licensed parts (Paper inherits GPL-3.0 from Bukkit/Spigot; some contributors chose MIT) | `compileOnly` and `testImplementation` only; not included in the built JAR | `third-party/Paper-LICENSE.md`, `third-party/Paper-GPL-3.0.md` |
| JUnit Jupiter | 5.11.4 | Eclipse Public License 2.0 | `testImplementation` only; not included in the built JAR | `third-party/JUnit-EPL-2.0.md` |
| kotlin-test / kotlin-test-junit5 | 2.2.21 | Apache License 2.0 | `testImplementation` only; not included in the built JAR | `third-party/Kotlin-LICENSE.txt`, `third-party/Apache-2.0.txt` |

## Build and CI tooling (not included in the built JAR)

| Component | Version | License | Use | Files |
|---|---|---|---|---|
| Gradle | 8.14.3 | Apache License 2.0 | Build tool used by GitHub Actions | `third-party/Apache-2.0.txt` |
| Kotlin Gradle plugin | 2.2.21 | Apache License 2.0 | Build-time compilation | `third-party/Kotlin-LICENSE.txt` |
| GradleUp Shadow plugin | 9.2.2 | Apache License 2.0 | Build-time shading/relocation | `third-party/Shadow-LICENSE.txt` |
| GitHub Actions `actions/checkout`, `actions/setup-java`, `gradle/actions/setup-gradle` | v4 | MIT License | CI checkout, JDK, and Gradle setup; not included in the built JAR | `third-party/GitHub-Actions-checkout-LICENSE.txt`, `third-party/GitHub-Actions-setup-java-LICENSE.txt`, `third-party/GitHub-Actions-setup-gradle-LICENSE.txt` |

## Verification notes

* The project source code uses Paper API classes only through its public API.
  Paper API is GPL-3.0 (with MIT-licensed parts) and is a compile-time/test
  dependency only; no Paper/Bukkit source code is copied into or bundled in
  this project's JAR.
* The Netty `NOTICE.txt` lists optional/derived components of Netty. The
  Netty `NOTICE.txt` is preserved in `third-party/Netty-NOTICE.txt` and in the
  built JAR under `META-INF/third-party/`.
* All runtime dependencies bundled in the JAR are permissively licensed
  (Apache-2.0, MIT, Bouncy Castle Licence, or dual Apache-2.0/EPL-1.0).
* No third-party source code, artwork, fonts, or audio with unconfirmed rights
  is included in the repository. The bundled `logo.svg` is an original project
  asset. Bootstrap is the official v5.3.3 distribution and carries its MIT
  copyright header.
