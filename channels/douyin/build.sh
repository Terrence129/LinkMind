#!/bin/sh
# Build on the target OS/CPU. The resulting dist folder is self-contained.
set -eu
here=$(CDPATH='' cd "$(dirname "$0")" && pwd)
sdk=${DOUYIN_IM_SOURCE:-"$here/../../../reference/channels/douyin-im"}
revision=f6eee669c39094224e00c6b877e1964d9da4e393
node=$(node -p 'process.execPath')
node_license=${NODE_LICENSE:-"$(dirname "$node")/../LICENSE"}
test -f "$node_license"
node -e 'if (+process.versions.node.split(".")[0] < 24) throw Error("Use Node.js 24 or newer")'
work=$(mktemp -d "$here/target.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
git -C "$sdk" archive "$revision" > "$work/sdk.tar"
cd "$work"
tar xf sdk.tar
export npm_config_manage_package_manager_versions=false
pnpm install --frozen-lockfile --ignore-scripts
node node_modules/typescript/bin/tsc
node scripts/build/copy-proto.mjs
node scripts/build/browser-bdms.mjs

mkdir -p bundle/sdk
cp "$node" bundle/node
cp "$node_license" bundle/NODE-LICENSE
cp -R lib package.json LICENSE THIRD_PARTY_NOTICES.md pnpm-lock.yaml bundle/sdk/
cp "$here"/src/*.mjs bundle/
# Reuse the exact Playwright runtime pinned by the frontend lockfile.
cp -R "$here/../../frontend/node_modules/playwright-core" bundle/playwright-core
cd bundle/sdk
pnpm install --prod --ignore-scripts --frozen-lockfile
# Keep correlation evidence before the SDK fills in a missing echo. Wire format is unchanged.
node --input-type=module <<'JS'
import {readFileSync,writeFileSync} from 'node:fs'
const file='lib/services/im/send.js'
const text=readFileSync(file,'utf8')
const target='return parseSendMessageResponse(decoded, clientMsgId);'
const source='const clientMsgId = crypto.randomUUID();'
if(text.split(target).length!==2 || text.split(source).length!==2) throw Error('Unrecognised SDK send path')
const instrumented="import {recordRequest} from '../../../../journal.mjs'\n"+
  text.replace(source,source+'\n        recordRequest(clientMsgId);')
writeFileSync(file,instrumented.replace(target,`return { ...parseSendMessageResponse(decoded, clientMsgId),
            requestClientId: clientMsgId,
            echoedClientId: decoded.body?.sendMessageBody?.clientMessageId };`))
JS
cd ..
printf '%s\n' "$revision" > SDK-REVISION
cd "$work"
./bundle/node --disable-warning=ExperimentalWarning bundle/entry.mjs --check
cd "$here"
if test -d dist; then mv dist "$work/previous"; fi
mv "$work/bundle" dist
