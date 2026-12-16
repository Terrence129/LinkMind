# Connector third-party notices

## [Hermes Agent](https://github.com/NousResearch/hermes-agent/tree/de69cdd79603bfeebed126d87c546e09e6011066)

The tool filters in `frontend/src/connector.ts` adapt `toolMatchesQuery` and `filterTools` in
`apps/desktop/src/app/capabilities/connectors/derive-tools.ts`. Directory fallback and its tests
adapt the local and remote search behavior from `tools/deferral.py` and
`tests/tools/test_connector_bridge_wiring.py`.
The Java search in `ToolSearch` ports BM25, rare-term admission and minimum query coverage
from `tools/tool_search_catalog.py`. `ConnectorTools` adapts its compact listing to show only
source names within a fixed budget. `ConnectorDirectory` adapts the empty-result source
summary in `tools/deferral.py`. `ToolSearchTest` ports the relevance floor examples from
`tests/tools/test_tool_search.py`. LinkMind keeps its own tokenization, account scopes and
exact source browsing, and considers only indexed query terms for admission. The admission
rule limits automatic schema loading. Lower-ranked summaries are still searchable.

```text
MIT License

Copyright (c) 2025 Nous Research

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

---

Third-Party Credentials and Fork Notice

Open-source forks and redistributions of Hermes Agent need their own Google
Cloud OAuth client and must not reuse Nous Research's Google Cloud OAuth Client
ID. A fork's or redistribution's own OAuth client will not get Connect with
Gemini access unless it is approved by Google. The MIT License above applies to
the software source code and does not grant permission to reuse Nous Research's
registered client credentials.
```

## [OpenClaw](https://github.com/openclaw/openclaw/tree/3882f42d261398e1fd45d8eb3f14b9480a7626d5)

The exact ID lookup in `Connections.resolve` and the tests in `ConnectorGrantTest` adapt the
lookup and narrowed permission cases from `src/agents/tool-search-catalog-lookup.ts`,
`src/agents/tool-search.test.ts` and `src/agents/tool-search-selection.test.ts`.

```text
MIT License

Copyright (c) 2026 OpenClaw Foundation

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness/tree/da0d9842537f4ce472691d53ad9467eaa5a0b0a8)

The account choice and recommendation recheck in `ConnectorActions` follow the eligibility
and stale card behavior of `packages/extensions/plugin-recommendations/src/skill.ts`,
`src/index.ts` and `tests/connectors.spec.ts` in the same package.

```text
MIT License

Copyright (c) 2026 DeepSeek

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## [FreeHand](https://github.com/microsoft/FreeHand/tree/a60d2bf0c0f1d26d81b2767942be0ee86b394fa9)

The connector settings in `Connectors.tsx`, `ConnectorSetup.tsx` and `connectors.css`
adapt the service picker, expandable connections, brand marks and MCP forms from
`src/freehand/web/workbench.js`, `app.js` and `app.css`.
See [Microsoft’s MIT license](frontend/LICENSE.FreeHand).

## Application icons

`frontend/src/connector-icons.json` contains four icons from FreeHand’s
`src/freehand/model-icons.json` (OpenAI, Vercel, Cloudflare and Microsoft) and
fourteen monochrome SVGs from [Simple Icons 13.21.0](https://github.com/simple-icons/simple-icons/tree/13.21.0/icons)
([CC0](https://github.com/simple-icons/simple-icons/blob/13.21.0/LICENSE.md)).
The marks identify the corresponding services. They belong to their respective owners.

[LobeHub icons](https://github.com/lobehub/lobe-icons) via FreeHand

```text
MIT License

Copyright (c) 2023 LobeHub

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## [Douyin Agent Bridge](https://github.com/Au-Cu/douyin-agent-bridge/tree/b878291b0782a94c6a8b7c0aa6ba00aabcbc17e6)

The optional Douyin web sender uses chat and inbox selectors and identity fields
from `src/douyin.mjs` and `src/inbox.mjs`. The bundled Playwright Core runtime
includes its Apache 2.0 license, NOTICE and third-party notices.

```text
MIT License

Copyright (c) 2026 Au-Cu

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
