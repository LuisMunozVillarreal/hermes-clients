import test from 'node:test';
import assert from 'node:assert/strict';
import { conversationAlerts } from './alerts.js';

const done = {type:'done', session:'a'};
const question = {type:'attention', request:true, session:'a'};
const chat = {id:'a', unread:1, firstUnreadId:'m', lastId:'m'};
const idle = {status:'idle', running:false, agents:[], processes:[], requests:[]};
function fixture() {
  const notices = [];
  const state = {online:true, sessions:[chat], activity:{sessions:{a:idle}}};
  const alerts = conversationAlerts(state, event => notices.push(event));
  return {notices, state, alerts};
}

test('a completion waits for review readiness and only rings once', () => {
  const {notices, state, alerts} = fixture();
  alerts.receive(done);
  alerts.receive(done);
  state.activity.sessions.a = {...idle, processes:[{status:'running'}]};
  alerts.refresh();
  assert.deepEqual(notices, []);
  state.activity.sessions.a = idle;
  alerts.refresh();
  alerts.refresh();
  alerts.receive(done);
  alerts.refresh();
  assert.deepEqual(notices, [{session:'a',cue:'done'}]);
  state.sessions = [{...chat,lastId:'next'}];
  alerts.receive(done);
  alerts.refresh();
  assert.equal(notices.length, 2);
});

test('questions ring immediately, errors do not sound like questions or completions', () => {
  const {notices, alerts} = fixture();
  alerts.receive(done);
  alerts.receive(question);
  alerts.refresh();
  alerts.receive({...question,request:false});
  assert.deepEqual(notices, [{session:'a',cue:'request'}, {session:'a',cue:null}]);
});

test('no replay of quiet, snoozed or already read updates', () => {
  const {notices,state,alerts} = fixture();
  alerts.receive({...question,quiet:true});
  state.sessions = [{...chat,snooze:Date.now()/1000+10}];
  alerts.receive(question);
  alerts.receive(done);
  state.sessions = [chat];
  alerts.refresh();
  alerts.receive(done);
  state.sessions = [{...chat,unread:0}];
  alerts.refresh();
  state.sessions = [{...chat,lastId:'other'}];
  alerts.refresh();
  assert.deepEqual(notices, []);
});
