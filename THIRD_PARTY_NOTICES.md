# Third-party notices

The [MIT license](LICENSE) at the root covers LinkMind's original contributions. Keep the following notices with the corresponding code. The notices also identify where to check the terms before shipping a modified version.

## Code and assets in this tree

| Component | Source and terms |
| --- | --- |
| Workspace, settings, animation and connector UI | [Microsoft FreeHand](https://github.com/microsoft/FreeHand/tree/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9), [MIT](frontend/LICENSE.FreeHand). The files under `frontend/src` include attribution comments. |
| Sign-in, registration and secret input | [LibreChat](https://github.com/danny-avila/LibreChat/tree/224024f0298dc91dd40fc6f76e2d5e186681aa18), [MIT](frontend/LICENSE.LibreChat). See [Account.tsx](frontend/src/Account.tsx). |
| Workspace glyphs | [OpenClaw](frontend/LICENSE.OpenClaw) (MIT) and [Lucide including Feather artwork](frontend/LICENSE.Lucide) (ISC and MIT). Keep both icon notices. |
| Tool discovery, lookup, connector settings and Douyin selectors | [Connector notices](CONNECTOR_NOTICES.md) identify the pinned Hermes Agent, OpenClaw, DeepSeek Harness, FreeHand and Douyin Agent Bridge sources and MIT terms. Retain the Hermes fork and credentials notice. |
| Service icons | [Icon credits](CONNECTOR_NOTICES.md#application-icons) cover LobeHub via FreeHand (MIT) and Simple Icons 13.21.0 (CC0). The names and logos identify third-party services. Check their separate trademark and brand rules before reuse. |
| WeChat emoji mapping and native client patch | [Agent WeChat](https://github.com/thisnick/agent-wechat/tree/95a1232ed4e0a531cbe1a45596921816dfe2ba66), [MIT](frontend/LICENSE.agent-wechat). See [emoji mapping](frontend/src/channelEmoji.ts) and [native build inputs](channels/wechat/README.md). |
| Charts | [Plot, D3 and helper notices](frontend/src/results/NOTICE.txt) (ISC and MIT). |
| Local ClawBot QR rendering | [qrcode.react 4.2.0](https://github.com/zpao/qrcode.react/tree/v4.2.0) ([ISC](frontend/LICENSE.qrcode.react)), including QR Code generator by Project Nayuki (MIT). |
| Maven Wrapper scripts and properties | [Apache Maven Wrapper 3.3.4](https://github.com/apache/maven-wrapper/tree/maven-wrapper-3.3.4), [Apache License 2.0](licenses/Maven-Wrapper-LICENSE.txt) and [NOTICE](licenses/Maven-Wrapper-NOTICE.txt). |

## Before distributing a build

- Resolve the actual [Java dependencies](backend/pom.xml) and [npm lockfile](frontend/package-lock.json). Inventory the libraries in the Spring Boot JAR and the chunks in `frontend/dist`, including lazy-loaded code. Keep applicable copyright, license and NOTICE files and fulfill any corresponding source requirements. This index covers source attributions and is not a complete binary inventory.
- In particular, Mermaid pulls in [elkjs](https://github.com/kieler/elkjs) (0.12.1 in the lockfile). Its manifest declares EPL-2.0 or GPL-3.0-or-later and the package includes an EPL-2.0 license. Check the chosen distribution terms and source availability for the ELK chunk. The installed khroma 2.1.0 package carries an MIT license even though its lock entry omits the field. Lightning CSS build packages declare MPL-2.0. Check the artifact rather than assuming every development tool ships.
- A clean source build does not require third-party desktop applications. The [WeChat packaging step](channels/wechat/README.md) uses separately supplied native code and media tools, including FFmpeg and FFprobe. The [Douyin bridge build](channels/douyin/build.sh) packages Playwright Core. Review the exact binaries, signatures, notices, source obligations and platform permissions separately before redistribution. Never commit extracted binaries or browser profiles.
- [Optional memory setup](scripts/setup-memory-models.sh) downloads tokenizers and model weights separately. Check the upstream model cards for [multilingual E5](https://huggingface.co/Xenova/multilingual-e5-small) and the [multilingual reranker](https://huggingface.co/cross-encoder/mmarco-mMiniLMv2-L12-H384-v1) before use or distribution.
- [MCP registry metadata](scripts/sync-connector-catalog.py), access to remote services and [financial datasets](docs/finance/data.md) have their own provenance and usage restrictions. Supply your own authorized accounts. A listing, fixture or citation does not confer a right to redistribute provider data or use another project's credentials.
