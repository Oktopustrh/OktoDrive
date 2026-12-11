// Google Apps Script web app. Deploy as owner; do not share the output folder or sheet.
// Set LOG_TOKEN in Script Properties to a unique high-entropy test-only token.
// Run setupCollector once from the editor, then deploy as a web app (execute as owner).
function setupCollector() {
  const p = PropertiesService.getScriptProperties();
  if (!p.getProperty('LOG_TOKEN'))
    p.setProperty('LOG_TOKEN', Utilities.getUuid().replace(/-/g, '') + Utilities.getUuid().replace(/-/g, ''));
  if (p.getProperty('LOG_TOKEN').length < 32) throw new Error('Invalid LOG_TOKEN');
  if (!p.getProperty('FOLDER_ID')) p.setProperty('FOLDER_ID', DriveApp.createFolder('OktoDrive TS – private testlogger').getId());
  if (!p.getProperty('SHEET_ID')) {
    const ss = SpreadsheetApp.create('OktoDrive TS – loggoversikt');
    const sh = ss.getSheets()[0];
    sh.setName('Loggmottak');
    sh.appendRow(['Mottatt UTC','Enhets-ID','APK','Batch-ID','Antall linjer','Feilmarkører','Loggfil']);
    sh.setFrozenRows(1);
    p.setProperty('SHEET_ID', ss.getId());
    DriveApp.getFileById(ss.getId()).moveTo(DriveApp.getFolderById(p.getProperty('FOLDER_ID')));
  }
  console.log('Loggoversikt: ' + SpreadsheetApp.openById(p.getProperty('SHEET_ID')).getUrl());
}
function reply_(body) {
  return ContentService.createTextOutput(JSON.stringify(body)).setMimeType(ContentService.MimeType.JSON);
}
function hash_(text) {
  return Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, text, Utilities.Charset.UTF_8)
    .map(b => ('0' + (b & 255).toString(16)).slice(-2)).join('');
}
function deviceSheet_(p) {
  const ss = SpreadsheetApp.openById(p.getProperty('SHEET_ID'));
  let sheet = ss.getSheetByName('Loggenheter');
  if (!sheet) {
    sheet = ss.insertSheet('Loggenheter');
    sheet.appendRow(['Enhets-ID','Navn på radio','Registrert UTC','Godkjent','Nøkkelhash']);
    sheet.setFrozenRows(1);
    sheet.hideColumns(5);
  }
  return sheet;
}
function deviceRecord_(sheet, id) {
  const count = sheet.getLastRow() - 1;
  if (count < 1) return null;
  const cell = sheet.getRange(2,1,count,1).createTextFinder(id).matchEntireCell(true).findNext();
  return cell === null ? null : sheet.getRange(cell.getRow(),1,1,5).getValues()[0];
}
function enroll_(p, x) {
  const sheet = deviceSheet_(p);
  const known = deviceRecord_(sheet, x.device);
  const tokenHash = hash_(x.token);
  if (known) {
    if (known[4] !== tokenHash) return reply_({ok:false});
    return reply_({ok:true,approved:known[3] === true});
  }
  const day = new Date().toISOString().slice(0,10);
  const current = p.getProperty('ENROLL_DAY') === day ? Number(p.getProperty('ENROLL_COUNT')) || 0 : 0;
  if (current >= 20 || sheet.getLastRow() >= 101) return reply_({ok:false});
  const name = typeof x.label === 'string' ? x.label.replace(/[\r\n\t]/g,' ').trim().slice(0,40) : '';
  const row = sheet.getLastRow() + 1;
  sheet.getRange(row,4).insertCheckboxes();
  sheet.getRange(row,1,1,5).setValues([[x.device, name ? "'" + name : 'Ukjent radio', new Date().toISOString(), false, tokenHash]]);
  p.setProperties({ENROLL_DAY:day, ENROLL_COUNT:String(current + 1)});
  SpreadsheetApp.flush();
  return reply_({ok:true,approved:false});
}
function doPost(e) {
  let lock;
  try {
    if (!e || !e.postData || e.postData.length > 350000) return reply_({ok:false});
    const x = JSON.parse(e.postData.contents);
    const p = PropertiesService.getScriptProperties();
    if (!x || typeof x.device !== 'string' || !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(x.device) ||
        typeof x.token !== 'string' || x.token.length < 32 || x.token.length > 128) return reply_({ok:false});
    if (x.action === 'enroll') {
      if (!/^[a-f0-9]{64}$/.test(x.token)) return reply_({ok:false});
      lock = LockService.getScriptLock();
      if (!lock.tryLock(10000)) return reply_({ok:false});
      return enroll_(p, x);
    }
    if (!/^[a-f0-9]{64}$/.test(x.batch) || !/^\d+\.\d+\.\d+$/.test(x.version) ||
        typeof x.log !== 'string' || !x.log.length || x.log.length > 110000) return reply_({ok:false});
    const token = p.getProperty('LOG_TOKEN');
    const legacy = token && token.length >= 32 && x.token === token;
    if (!legacy) {
      const sheet = SpreadsheetApp.openById(p.getProperty('SHEET_ID')).getSheetByName('Loggenheter');
      const record = sheet && deviceRecord_(sheet, x.device);
      if (!record || record[3] !== true || record[4] !== hash_(x.token)) return reply_({ok:false});
    }
    if (hash_(x.log) !== x.batch) return reply_({ok:false});
    lock = LockService.getScriptLock();
    if (!lock.tryLock(10000)) return reply_({ok:false});
    const sh = SpreadsheetApp.openById(p.getProperty('SHEET_ID')).getSheetByName('Loggmottak');
    const folder = DriveApp.getFolderById(p.getProperty('FOLDER_ID'));
    const last = sh.getLastRow();
    const existing = last > 1 && sh.getRange(2,4,last-1,1).createTextFinder(x.batch).matchEntireCell(true).findAll()
      .some(cell => sh.getRange(cell.getRow(),2).getValue() === x.device);
    if (!existing) {
      const name = x.device + '_' + x.batch + '.txt';
      const files = folder.getFilesByName(name);
      const file = files.hasNext() ? files.next() : folder.createFile(name, x.log, MimeType.PLAIN_TEXT);
      const errors = x.log.split('\n').filter(l => /CRASH|UI_STALL delay|COMMAND FAILED|RX error|TX error|LOGIN_FAILURE|UPLOAD_FAILED|overflow|EPERM|error=synthetic/i.test(l)).length;
      sh.getRange(sh.getLastRow()+1,3).setNumberFormat('@');
      sh.appendRow([new Date().toISOString(),x.device,"'" + x.version,x.batch,x.log.split('\n').filter(Boolean).length,errors,file.getUrl()]);
      SpreadsheetApp.flush();
    }
    return reply_({ok:true,batch:x.batch});
  } catch (_) {
    return reply_({ok:false});
  } finally {
    if (lock && lock.hasLock()) lock.releaseLock();
  }
}

// Health check exposes no logs or credentials.
function doGet() {
  return reply_({ok:true,service:'OktoDrive TS loggmottak',protocol:2});
}

// Synthetic diagnostics only; retain the single row as a commissioning receipt.
function testCollector() {
  setupCollector();
  const p = PropertiesService.getScriptProperties();
  const sh = SpreadsheetApp.openById(p.getProperty('SHEET_ID')).getSheetByName('Loggmottak');
  const log = new Date().toISOString() + ' v0.2.8 session=commissioning TEST receiver error=synthetic\n';
  const batch = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, log, Utilities.Charset.UTF_8)
    .map(b => ('0' + (b & 255).toString(16)).slice(-2)).join('');
  const x = {token:p.getProperty('LOG_TOKEN'), device:'00000000-0000-4000-8000-000000000001',
    batch:batch, version:'0.2.8', log:log};
  function post(value) {
    return JSON.parse(doPost({postData:{contents:JSON.stringify(value),length:JSON.stringify(value).length}}).getContent());
  }
  function check(ok, label) { if (!ok) throw new Error('FAIL: ' + label); console.log('PASS: ' + label); }
  const before = sh.getLastRow();
  check(!post(Object.assign({}, x, {token:'invalid'})).ok, 'wrong token rejected');
  check(!post(Object.assign({}, x, {batch:'0'.repeat(64)})).ok, 'corrupt batch rejected');
  check(sh.getLastRow() === before, 'invalid requests did not create rows');
  check(post(x).batch === batch, 'valid batch acknowledged');
  check(sh.getLastRow() === before + 1, 'one index row created');
  check(post(x).batch === batch && sh.getLastRow() === before + 1, 'retry acknowledged without duplicate');
  const file = DriveApp.getFolderById(p.getProperty('FOLDER_ID')).getFilesByName(x.device + '_' + batch + '.txt').next();
  check(file.getBlob().getDataAsString() === log, 'Drive log contents verified');
  check(Number(sh.getRange(before + 1,6).getValue()) === 1, 'error marker counted');
  console.log('Collector tests complete. No radio audio was sent.');
}
