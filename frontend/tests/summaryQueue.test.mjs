import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createSummaryQueue} from '../src/utils/summaryQueue.ts';

test('关闭时使用刚采集的快照，旧请求完成后才保存最后一份', async () => {
  const events = [];
  let unblock;
  const first = new Promise(resolve => { unblock = resolve; });
  const q = createSummaryQueue(async n => {
    events.push(n);
    if (n === 1) await first;
  });
  q.observe(1, 0);
  await Promise.resolve();
  q.observe(2, 8000);
  q.observe(3, 16000);
  const done = q.finish(4);
  assert.equal(q.finish(99), done);
  q.observe(5, 24000);
  assert.deepEqual(events, [1]);
  unblock();
  assert.equal(await done, true);
  await q.finish();
  assert.deepEqual(events, [1,4]);
});

test('失败可以重试，重试固定使用退出时的快照', async () => {
  const sent = [];
  const q = createSummaryQueue(async n => {
    sent.push(n);
    if (sent.length === 1) throw new Error('timeout');
  });
  assert.equal(await q.finish(20), false);
  assert.equal(await q.finish(21), true);
  assert.deepEqual(sent, [20,20]);
});

test('最后七秒内的摘要也要发送，没有样本时不产生请求', async () => {
  const sent = [];
  const q = createSummaryQueue(async x => sent.push(x));
  await q.observe(1, 0);
  q.observe(2, 5000);
  assert.deepEqual(sent, [1]);
  await q.finish();
  assert.deepEqual(sent, [1,2]);
  const empty = createSummaryQueue(() => assert.fail());
  assert.equal(await empty.finish(), true);
});
