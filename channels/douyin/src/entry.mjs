import {createInterface} from 'node:readline'
import {createClient, configureLogger} from './sdk/lib/index.js'
import {Journal} from './journal.mjs'
import {Bridge} from './bridge.mjs'
import {accountId} from './content.mjs'

process.umask(0o077)
configureLogger({level:'silent'})
if (process.argv[2] === '--check') {
  const client=createClient({autoLoad:false, dataDir:'.'})
  if (!client || typeof client.createAccount!=='function') process.exitCode=1
} else {
  const input=createInterface({input:process.stdin,crlfDelay:Infinity})
  const write = data => process.stdout.write(JSON.stringify(data)+'\n')
  let bridge
  input.on('close', () => process.exit(0))
  const lines=input[Symbol.asyncIterator]()
  const authorize=async()=>{
    write({authorize:true})
    return (await lines.next()).value==='true'
  }
  for await (const line of lines) {
    try {
      const r=JSON.parse(line)
      if (r.op==='start' && !bridge && r.protocol===1 && (r.expected==='' || accountId(r.expected)) && (!r.account || r.account===r.expected)) {
        const client=createClient({autoLoad:false, dataDir:process.cwd()})
        bridge=new Bridge(client, r.expected, uid => new Journal(uid+'.sqlite'), Boolean(r.account))
        write({protocol:1})
      } else if (r.op==='stop') {
        await bridge?.web?.close()
        await bridge?.client.logout()
        process.exit(0)
      } else {
        const result=await bridge.handle(r,authorize)
        if (r.op==='send' || r.op==='receipt') {
          write({...result, operation:r.operation, account:bridge.uid, thread:r.thread})
        } else write(result)
      }
    } catch { write({error:'UNAVAILABLE'}) }
  }
}
