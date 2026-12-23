import assert from 'node:assert/strict'
import { test } from 'node:test'
import { verdict } from './verdict.mjs'

const row = ['7','200','200','abc']
const log = 'NOOP abc 7'
for (const [expected,rows,logs] of [
  ['success',[row],[log]],
  ['missing trigger',[],[]],
  ['missing callback',[['7','200','0','NULL']],[log]],
  ['trigger failed',[['7','500','0','NULL']],[]],
  ['execution failed',[['7','200','500','abc']],[log]],
  ['duplicate',[row,row],[log]],
  ['duplicate',[row],[log,log]],
  ['execution mismatch',[row],['NOOP abc 8']]
]) test(expected,()=>assert.equal(verdict(rows,logs,'abc'),expected))
