export function verdict(rows, executions, run) {
  if (!rows.length) return 'missing trigger'
  if (rows.length !== 1 || executions.length > 1) return 'duplicate'
  const [id, trigger, handle, message] = rows[0]
  if (trigger !== '200') return 'trigger failed'
  if (handle === '0') return 'missing callback'
  if (handle !== '200') return 'execution failed'
  if (message !== run || executions[0] !== 'NOOP '+run+' '+id) return 'execution mismatch'
  return 'success'
}
