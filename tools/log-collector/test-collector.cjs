const fs = require('fs');
const vm = require('vm');
const crypto = require('crypto');
const assert = require('assert');
const rows = [];
const files = new Map();
let locks = 0;
const props = new Map();
const sheet = {
 setName(){},appendRow(row){rows.push(row)},setFrozenRows(){},getLastRow(){return rows.length},
 getRange(row,col,height,width){return {
  getValue(){return rows[row-1][col-1]},
  createTextFinder(value){return {matchEntireCell(){return this},findAll(){return rows.map((r,i)=>[r,i]).filter(([r,i])=>i>0&&r[col-1]===value).map(([r,i])=>({getRow:()=>i+1}))}}}
 }}
};
const folder = {getId:()=> 'folder',getFilesByName(name){const file=files.get(name);return {hasNext:()=>!!file,next:()=>file}},createFile(name,body){const file={getUrl:()=> 'https://drive.google.com/file/'+name,getBlob:()=>({getDataAsString:()=>body})}; files.set(name,file);return file}};
const ss = {getId:()=> 'sheet',getUrl:()=> 'https://docs.google.com/spreadsheets/d/test',getSheets:()=>[sheet],getSheetByName:()=>sheet};
const context = {
 console, PropertiesService:{getScriptProperties:()=>({getProperty:k=>props.get(k),setProperty(k,v){props.set(k,v)}})},
 DriveApp:{createFolder:()=>folder,getFolderById:()=>folder,getFileById:()=>({moveTo(){}})},
 SpreadsheetApp:{create:()=>ss,openById:()=>ss,flush(){}},
 Utilities:{getUuid:crypto.randomUUID,DigestAlgorithm:{SHA_256:'SHA-256'},Charset:{UTF_8:'utf8'},computeDigest(a,t){return [...crypto.createHash('sha256').update(t).digest()]}},
 MimeType:{PLAIN_TEXT:'text/plain'},ContentService:{MimeType:{JSON:'json'},createTextOutput(text){return {setMimeType(){return this},getContent:()=>text}}},
 LockService:{getScriptLock:()=>({tryLock(){locks++;return true},hasLock:()=>locks>0,releaseLock(){locks--}})}
};
vm.createContext(context);
vm.runInContext(fs.readFileSync('tools/log-collector/Code.gs','utf8'),context);
context.testCollector();
assert.equal(locks,0);assert.equal(files.size,1);assert.equal(rows.length,2);
assert.equal(JSON.parse(context.doPost(null).getContent()).ok,false);
assert.equal(JSON.parse(context.doGet().getContent()).protocol,1);
context.setupCollector();assert.equal(props.size,3);assert.equal(rows.length,2);
console.log('PASS: malformed request, health check, idempotent setup, lock released');
