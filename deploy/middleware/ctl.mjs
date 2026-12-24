import { verdict } from './verdict.mjs'
import { execFileSync } from 'node:child_process'
import { randomBytes, createHash } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { createServer, createConnection } from 'node:net'
import { setTimeout as delay } from 'node:timers/promises'
import { parseEnv } from 'node:util'
import { fileURLToPath } from 'node:url'

process.chdir(fileURLToPath(new URL('.', import.meta.url)))
const [action, project = 'routelens', arg] = process.argv.slice(2)
const run = randomBytes(16).toString('hex')
const sha = '07B568CAC6AC7C20FB6558B45AFFB762016682957E7B9AF2A4ED410BAC0C5452'
const template = readFileSync('.env.example','utf8')
const env = existsSync('.env') ? parseEnv(readFileSync('.env','utf8')) : {}
const ports = Object.keys(parseEnv(template)).filter(k => k.endsWith('_PORT'))
let end, phase, planned = []
function requireOk(ok, label) {
  if (!ok) throw Error(label)
}
function remaining() {
  const ms = end - Date.now()
  requireOk(ms > 0, 'timeout')
  return ms
}
function dc(args, input, limit = 60000) {
  try {
    return execFileSync('docker', ['compose','-p',project,'--profile','*',...args], {
      timeout: Math.min(remaining(), limit), input, encoding:'utf8', windowsHide:true,
      env:{...process.env,...env}, stdio:['pipe','pipe','pipe']
    }).trim()
  } catch (e) {
    if (e.stdout?.match(/^SENT /m)) console.log(e.stdout.match(/^SENT .+$/m)[0])
    const evidence = (e.stdout+'\n'+e.stderr).match(/FAILED (connect|send|consume|ack) \w+/)?.[0]
    throw Error(evidence || (e.code === 'ETIMEDOUT' ? 'timeout' : 'compose ' + args[0]))
  }
}
async function stage(name, seconds, work, shared = false) {
  phase = name
  const start = Date.now()
  if (!shared) end = start + seconds * 1000
  await work()
  remaining()
  console.log('OK', name, Date.now()-start, 'ms')
}
async function waitFor(test) {
  while (!await test()) await delay(Math.min(1000,remaining()))
}
async function config() {
  const seen = new Set()
  for (const key of Object.keys(parseEnv(template))) {
    const value = env[key] || ''
    requireOk(ports.includes(key) ? /^\d{4,5}$/.test(value) && +value>=1024 && +value<=65535
      : /^[a-f0-9]+$/.test(value) && value.length===(key==='ADMIN_PASSWORD'?20:32) && new Set(value).size >= 8, key)
    requireOk(!seen.has(value), 'duplicate '+key)
    seen.add(value)
  }
  dc(['config','--quiet'])
  if (action !== 'up' && action !== 'preflight') return
  const active = dc(['ps','--format','{{.Service}}'])
  requireOk(!active, 'project active, use check or stop first')
  for (const key of ports) {
    await new Promise((resolve,reject)=>{
      const server = createServer()
      server.once('error',()=>reject(Error('port '+env[key])))
      server.listen(+env[key],'127.0.0.1',()=>server.close(resolve))
    })
  }
}
function schema() {
  const data = readFileSync('.local/release.sql')
  requireOk(createHash('sha256').update(data).digest('hex').toUpperCase() === sha,'SQL checksum')
  return data.toString('utf8').split('INSERT INTO')[0]
}
function sql(query, user='root') {
  const secret = {root:env.MYSQL_ROOT_PASSWORD, probe:env.PROBE_PASSWORD,
    app:env.APP_PASSWORD, scheduler:env.JOB_DB_PASSWORD}[user]
  return dc(['exec','-T','mysql','sh','-ec',
    'read -r MYSQL_PWD; export MYSQL_PWD; exec mysql --batch --skip-column-names --default-character-set=utf8mb4 -u '+user],
    secret+'\n'+query+'\n')
}
function database(init) {
  const ddl = schema()
  const count = sql("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name IN ('xxl_job','rl_verify','routelens')")
  if (init && count === '0') {
    sql(ddl + `
      INSERT INTO xxl_job_lock VALUES ('schedule_lock');
      INSERT INTO xxl_job_user(username,password,role) VALUES ('admin',MD5('${env.ADMIN_PASSWORD}'),1);
      CREATE DATABASE routelens;
      CREATE DATABASE rl_verify;
      CREATE TABLE rl_verify.markers(id CHAR(32) PRIMARY KEY);
      CREATE TABLE rl_verify.installation(version VARCHAR(100) PRIMARY KEY);
      CREATE VIEW rl_verify.jobs AS
        SELECT g.app_name,g.address_list,j.id,j.executor_handler,j.schedule_type,j.trigger_status,
          j.executor_fail_retry_count,j.child_jobid,j.glue_type
        FROM xxl_job.xxl_job_group g LEFT JOIN xxl_job.xxl_job_info j ON j.job_group=g.id
        WHERE g.app_name='rl-check';
      CREATE VIEW rl_verify.results AS
        SELECT l.id,l.executor_param,l.trigger_code,l.handle_code,l.handle_msg
        FROM xxl_job.xxl_job_log l JOIN rl_verify.jobs j ON j.id=l.job_id
        WHERE j.executor_handler='rlNoop';
      CREATE USER 'app'@'%' IDENTIFIED BY '${env.APP_PASSWORD}';
      CREATE USER 'scheduler'@'%' IDENTIFIED BY '${env.JOB_DB_PASSWORD}';
      CREATE USER 'probe'@'%' IDENTIFIED BY '${env.PROBE_PASSWORD}';
      GRANT SELECT,INSERT,UPDATE,DELETE ON routelens.* TO 'app'@'%';
      GRANT SELECT,INSERT,UPDATE,DELETE ON xxl_job.* TO 'scheduler'@'%';
      GRANT SELECT,INSERT,DELETE ON rl_verify.markers TO 'probe'@'%';
      GRANT SELECT ON rl_verify.jobs TO 'probe'@'%';
      GRANT SELECT ON rl_verify.results TO 'probe'@'%';
      INSERT INTO rl_verify.installation VALUES ('3.1.1:${sha}');`)
  } else requireOk(count==='3','partial schema: back up and repair')
  const names = [...ddl.matchAll(/CREATE TABLE .(xxl_job_\w+)./g)].map(m=>"'"+m[1]+"'")
  requireOk(names.length===8 && sql(`SELECT COUNT(*) FROM information_schema.tables
    WHERE table_schema='xxl_job' AND table_name IN (${names.join(',')});
    SELECT version FROM rl_verify.installation;
    SELECT COUNT(*) FROM xxl_job.xxl_job_user WHERE username='admin' AND password=MD5('${env.ADMIN_PASSWORD}');`)
    === '8\n3.1.1:'+sha+'\n1','schema/version/credentials mismatch')
  const output = dc(['exec','-T','mysql','sh','-ec',`
    read -r MYSQL_PWD
    export MYSQL_PWD
    mysql -BN -uscheduler -e "SELECT COUNT(*) FROM xxl_job.xxl_job_lock"
    read -r MYSQL_PWD
    mysql -BN -uapp routelens -e "SELECT 1"
    if mysql -BN -uapp -e "SELECT 1 FROM xxl_job.xxl_job_lock" 2>/tmp/rl-denied; then exit 1; fi
    grep -Eq 'ERROR (1142|1044)' /tmp/rl-denied
    rm -f /tmp/rl-denied
  `],env.JOB_DB_PASSWORD+'\n'+env.APP_PASSWORD+'\n')
  requireOk(output==='1\n1','permissions')
  marker('cycle',run)
}
function marker(mode,id) {
  requireOk(/^[0-9a-f]{32}$/.test(id || ''),'marker id')
  const where = " FROM rl_verify.markers WHERE id='"+id+"'"
  const create = "INSERT INTO rl_verify.markers VALUES ('"+id+"');"
  const read = "SELECT id"+where+";"
  const remove = "DELETE"+where+"; SELECT COUNT(*)"+where+";"
  const query = {cycle:create+read+remove,keep:create+read,read,remove}[mode]
  const expected = mode==='remove'?'0':mode==='cycle'?id+'\n0':id
  requireOk(sql(query,'probe')===expected,'marker '+mode)
  if(mode!=='cycle') console.log(mode,id)
}
function redis() {
  const key = 'rl:check:'+run
  const result = dc(['exec','-T','redis','sh','-ec',
    'env -u REDISCLI_AUTH redis-cli ping | grep -q NOAUTH; exec redis-cli --raw'],
    'SET '+key+' '+run+' EX 60\nGET '+key+'\nTTL '+key+'\nDEL '+key+'\nEXISTS '+key+'\n').split(/\r?\n/)
  const [ok,value,ttl,removed,exists] = result
  requireOk(ok==='OK' && value===run && +ttl>0 && +ttl<=60 && removed==='1' && exists==='0','read/TTL/delete')

}
async function port(key) {
  await waitFor(()=>new Promise(resolve=>{
    const s = createConnection(+env[key],'127.0.0.1')
    const done = value => {s.destroy(); resolve(value)}
    s.setTimeout(Math.min(1500,remaining()),()=>done(false))
    s.once('error',()=>done(false))
    s.once('connect',()=>done(true))
  }))
}
async function routes(init, topic='RL_CHECK') {
  await port('MQ_PORT')
  // The Proxy may accept TCP connections before the Broker registers.
  if (init) {
    await waitFor(()=>dc(['exec','-T','broker','sh','mqadmin','clusterList',
      '-n','namesrv:9876']).includes('rl-broker'))
  }
  const script = `
    export NAMESRV_ADDR=namesrv:9876
    if [ "$1" = init ]; then
      if ! grep -qs '"RL_CHECK"' /home/rocketmq/store/config/topics.json; then
        sh mqadmin updateTopic -c DefaultCluster -t RL_CHECK -r 1 -w 1
      fi
      if ! grep -qs '"RL_CHECK_GROUP"' /home/rocketmq/store/config/subscriptionGroup.json; then
        sh mqadmin updateSubGroup -c DefaultCluster -g RL_CHECK_GROUP
      fi
    fi
    sh mqadmin topicRoute -t RL_CHECK
    # Persisting the group metadata can lag behind the admin response.
    for attempt in 1 2 3 4 5; do
      grep -qs '"RL_CHECK_GROUP"' /home/rocketmq/store/config/subscriptionGroup.json && exit 0
      sleep 1
    done
    exit 1
  `.replaceAll('RL_CHECK',topic)
  const result = dc(['exec','-T','broker','sh','-ec',script,'sh',init?'init':'read'])
  if (!result.includes('rl-broker')) {
    await waitFor(()=>dc(['exec','-T','broker','sh','mqadmin','topicRoute',
      '-n','namesrv:9876','-t',topic]).includes('rl-broker'))
  }
}
function message(mode) {
  const output = dc(['run','--rm','--no-deps','-T','client','MessageProbe',run,mode])
  for (const line of output.split('\n')) if (/^(SENT|ACK) /.test(line)) console.log(line)
  requireOk(output.includes('ACK '+run+' version=1'),'confirmation')
}
async function login(password=env.ADMIN_PASSWORD) {
  const address = 'http://127.0.0.1:'+env.ADMIN_PORT+'/xxl-job-admin/login'
  const response = await fetch(address,{method:'POST',redirect:'error',
    body:new URLSearchParams({userName:'admin',password}),
    signal:AbortSignal.timeout(Math.min(4000,remaining()))})
  return (await response.json()).code===200
}
function configured() {
  const job = sql("SELECT * FROM rl_verify.jobs", 'probe')
  requireOk(/^rl-check\t[^\n]*\t\d+\trlNoop\tNONE\t0\t0\t(NULL)?\tBEAN$/.test(job),
    'expected one stopped rlNoop task, see README')
  return job.split('\t')[1] === 'http://executor:9999/'
}
function results() {
  const data = sql("SELECT id,trigger_code,handle_code,handle_msg FROM rl_verify.results WHERE executor_param='"+run+"'",'probe')
  return data ? data.split('\n').map(row=>row.split('\t')) : []
}
async function dispatch() {
  try {
    await stage('registration',90,async()=>{
      configured()
      dc(['up','-d','--no-deps','executor'])
      await waitFor(()=>configured() && dc(['ps','--status','running','--services']).split('\n').includes('executor'))
    })
    await stage('manual',180,async()=>{
      console.log('Trigger rlNoop once with parameter:',run)
      await waitFor(()=>results().length>0)
    })
    await stage('callback',65,async()=>{
      // Keep observing for 60 seconds even after the first success.
      const until = Date.now()+60000
      while (Date.now()<until) {
        await delay(Math.min(3000,until-Date.now()))
        requireOk(dc(['ps','--services','--status','running']).split('\n').includes('executor'),'executor offline')
      }
      const rows = results()
      const logs = dc(['logs','--no-color','--no-log-prefix','executor']).split(/\r?\n/)
        .filter(line=>line.startsWith('NOOP '+run+' '))
      const state = verdict(rows,logs,run)
      requireOk(state==='success',state)
      requireOk(configured(),'registration')
      console.log('NOOP verified',run,'log',rows[0][0],'trigger=200 callback=200 count=1')
    })
  } finally {
    end=Date.now()+35000
    dc(['stop','-t','10','executor'])
  }
}
async function main() {
  requireOk(/^rl[a-z0-9-]*$|^routelens$/.test(project),'project')
  if (action === 'init') {
    const local = template.replace(/^(\w+)=$/gm,(_,k)=>k+'='+randomBytes(k==='ADMIN_PASSWORD'?10:16).toString('hex'))
    writeFileSync('.env',local,{flag:'wx',mode:0o600})
    return
  }
  if (action === 'prepare') {
    mkdirSync('.local',{recursive:true})
    if (!existsSync('.local/release.sql')) execFileSync('curl.exe',['-fsSL','--retry','2','--max-time','60',
      'https://raw.githubusercontent.com/xuxueli/xxl-job/3.1.1/doc/db/tables_xxl_job.sql','-o','.local/release.sql'])
    schema()
    return
  }
  if (action==='stop') return stage('stop',90,()=>dc(['down','--timeout','10'],undefined,85000))
  await stage('config',20,config)
  if (action==='preflight') return
  if (action==='tasks') {
    await stage('task schema',30,()=>{
      sql(readFileSync('migrations/V001__evaluation.sql','utf8'))
      sql(readFileSync('migrations/V002__streaming.sql','utf8'))
      sql(readFileSync('migrations/V003__budget.sql','utf8'))
      requireOk(sql('SELECT GROUP_CONCAT(version ORDER BY version) FROM routelens.evaluation_schema','app')==='1,2,3','schema version')
      requireOk(sql(`SELECT COUNT(*) FROM information_schema.referential_constraints
        WHERE constraint_schema='routelens' AND referenced_table_name='evaluation_task'`)==='5','foreign keys')
    })
    return stage('task routes',60,()=>routes(true,'RL_EVALUATION_TASK'))
  }
  if (['keep','read','remove'].includes(action)) return stage('marker',30,()=>marker(action,action==='keep'?run:arg))
  if (action==='storage') {
    await stage('MySQL',30,()=>database(true))
    return stage('Redis',30,redis)
  }
  if (action==='dispatch') return dispatch()
  if (action==='mq'||action==='pause') return stage('message',30,()=>message(action))
  if (action==='routes') return stage('RocketMQ',45,()=>routes(true))
  if (action==='up'||action==='check'||action==='ready') {
    const init = action==='up'
    planned = [...(init?['containers']:[]),'MySQL','Redis','RocketMQ','XXL-Job']
    if (action==='check') planned.push('message','registration','manual','callback')
    if (init) {
      schema()
      await stage('containers',180,()=>dc(['up','-d','--wait','mysql','redis','proxy'],undefined,remaining()))
    }
    await stage('MySQL',30,async()=>{database(init);await port('MYSQL_PORT')},init)
    await stage('Redis',30,async()=>{redis();await port('REDIS_PORT')},init)
    await stage('RocketMQ',45,()=>routes(init),init)
    await stage('XXL-Job',30,async()=>{
      if(init) dc(['up','-d','admin'])
      await waitFor(()=>login().catch(()=>false))
      requireOk(!await login('123456'),'default credentials')
    },init)
    if (action==='check') {
      await stage('message',30,()=>message('mq'))
      await dispatch()
    }
    return
  }
  throw Error('unknown command')
}
main().catch(e=>{
  const reason = e.code || e.message || "failure"
  console.error('FAILED',phase || action, String(reason).split('\n')[0].slice(0,90))
  for (const name of planned.slice(planned.indexOf(phase)+1)) console.error('SKIPPED',name)
  process.exitCode=1
})
