// Run with: node tests/offline-regression.cjs
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const html = fs.readFileSync('index.html', 'utf8');
for (const match of html.matchAll(/<script(?:\s[^>]*)?>([\s\S]*?)<\/script>/g)) new vm.Script(match[1]);
for (const [weight, file] of [[400,'Regular'],[500,'Medium'],[700,'Bold']]) {
  assert.match(html, new RegExp(`Vazirmatn-${file}\\.woff2[^}]*font-weight:${weight}`));
  assert.ok(fs.statSync(`assets/fonts/Vazirmatn-${file}.woff2`).size > 0);
}
const begin = html.indexOf('function validateBackup(data){');
const end = html.indexOf('\nasync function importBackup(', begin);
assert.ok(begin >= 0 && end > begin);
const context = vm.createContext({defaultState:()=>({settings:{sound:true,volume:0.8,pom:{focus:25,short:5,long:15},med:10,deep:60}})});
vm.runInContext(html.slice(begin,end), context);
const goal = {id:'g1',name:'هدف',totalDays:2,startSerial:2460000,days:{1:{notes:{did:'یادداشت'},tasks:[{id:'t1',text:'وظیفه',done:true}]}}};
const full = {type:'masir-full',v:1,activeGoalId:'g1',goals:{g1:goal},timers:{deep:{dur:60000,endAt:1234,left:10,running:true,done:false,extra:{},_sig:'old'}},settings:{sound:false},alerts:[{id:'a1',title:'یادآوری',serial:2469000,time:'12:00',enabled:true}]};
const restored = context.validateBackup(full).next;
assert.equal(restored.goals.g1.days[1].notes.did, 'یادداشت');
assert.equal(restored.timers.deep.dur,60000);
assert.equal(restored.timers.deep._sig,undefined);
assert.equal(restored.alerts[0].enabled,true);
for (const invalid of [
  {goals:[]}, {...full,v:2}, {...full,goals:{g1:{...goal,days:{1:{notes:{},tasks:'bad'}}}}},
  {...full,goals:{g1:{...goal,days:{1:{notes:{},tasks:[],rating:999999999}}}}},
  {...full,alerts:[{id:'a1'}]}, {...full,activeGoalId:'missing'}
]) assert.throws(()=>context.validateBackup(invalid));
const onEnd = html.slice(html.indexOf('function onTimerEnd(id)'),html.indexOf('function tickTimers()'));
assert.doesNotMatch(onEnd, /Alarm\.start|Notification\(/);
const timerService = fs.readFileSync('android/app/src/main/java/com/goaltracker/app/TimerService.kt','utf8');
assert.doesNotMatch(timerService,/postFinishedNotification/);
console.log('JavaScript syntax, local font declarations, backup validation and timer notification checks passed.');
