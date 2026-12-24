#!/usr/bin/env node
// 기획서(PRD)와 기술설계서(TDD)를 한 페이지로 묶어 docs/prd-tdd-map.html을 만든다.
//   node tools/prd-tdd-map/build.js                    docs에서 가장 높은 버전을 자동 선택
//   node tools/prd-tdd-map/build.js <prd.md> <tdd.md>  파일을 직접 지정
// docs/requirements.md와 docs/architecture.md가 있으면 확정한 규칙과 결정도 함께 넣는다.
const fs = require('fs');
const path = require('path');

const docs = path.resolve(__dirname, '../../docs');
const out = path.join(docs, 'prd-tdd-map.html');
const fail = msg => { console.error('오류: ' + msg); process.exit(1); };

function latest(kind) {
  const re = new RegExp(`-${kind}-v(\\d+(?:\\.\\d+)*)\\.md$`);
  const found = fs.readdirSync(docs).filter(f => re.test(f))
    .sort((a, b) => re.exec(a)[1].localeCompare(re.exec(b)[1], 'en', { numeric: true }));
  if (!found.length) fail(`docs에 *-${kind}-v<버전>.md 파일이 없습니다.`);
  return path.join(docs, found.pop());
}

const args = process.argv.slice(2);
if (args.length !== 0 && args.length !== 2) fail('인자는 없거나 <prd.md> <tdd.md> 두 개여야 합니다.');
const [prdFile, tddFile] = args.length ? args.map(f => path.resolve(f)) : [latest('prd'), latest('tdd')];
for (const f of [prdFile, tddFile]) if (!fs.existsSync(f)) fail(`파일이 없습니다: ${f}`);

const prd = fs.readFileSync(prdFile, 'utf8');
const tdd = fs.readFileSync(tddFile, 'utf8');
const optional = f => { const p = path.join(docs, f); return fs.existsSync(p) ? fs.readFileSync(p, 'utf8') : ''; };
const req = optional('requirements.md');
const arch = optional('architecture.md');
const label = (kind, f) => `${kind} ${(/-(v\d+(?:\.\d+)*)\.md$/.exec(f) || [, path.basename(f)])[1]}`;
const data = JSON.stringify({ prd, tdd, req, arch, prdLabel: label('PRD', prdFile), tddLabel: label('TDD', tddFile) }).replace(/</g, '\\u003c');

const template = fs.readFileSync(path.join(__dirname, 'template.html'), 'utf8');
if (!template.includes('/*DATA*/null')) fail('template.html에 /*DATA*/null 자리가 없습니다.');
fs.writeFileSync(out, template.replace('/*DATA*/null', () => data));

console.log(`기획서  ${path.basename(prdFile)}\n설계서  ${path.basename(tddFile)}\n생성    ${path.relative(process.cwd(), out)}`);

// 설계서가 기획서에 없는 요구사항을 가리키면 그 선은 그려지지 않으므로 알려준다
const known = new Set([...prd.matchAll(/^\| (R\d\d-\d\d) \|/gm)].map(m => m[1]));
const unknown = [...new Set([...tdd.matchAll(/R\d\d-\d\d/g)].map(m => m[0]))].filter(id => !known.has(id));
if (!known.size) console.warn('경고: 기획서에서 요구사항 표(| R01-01 | ...)를 찾지 못했습니다.');
if (unknown.length) console.warn(`경고: 기획서에 없는 요구사항 ID: ${unknown.join(', ')}`);

// 요구사항 문서의 표기가 바뀌면 규칙이나 연결선이 조용히 빠지므로 알려준다
if (req) {
  const rules = new Set([...req.matchAll(/^\| (R\d\d-\d\d) \|.*\| (?:명세|테스트) \|$/gm)].map(m => m[1]));
  const decided = new Set([...req.matchAll(/\(사용자 결정, (Q\d\d)\)$/gm)].map(m => m[1]));
  const linked = new Set([...req.matchAll(/^\| (Q\d\d|R\d\d-\d\d) \| (?:TD|DEC)-/gm)].map(m => m[1]));
  console.log(`요구사항 규칙 ${rules.size}개, 결정 ${decided.size}개`);
  const warn = (msg, ids) => ids.length && console.warn(`경고: ${msg}: ${ids.join(', ')}`);
  warn('requirements.md에 규칙이 없는 기획서 요구사항', [...known].filter(id => !rules.has(id)));
  warn('"설계와 연결" 표에 없는 결정·추가 규칙', [...decided, ...[...rules].filter(id => !known.has(id))].filter(id => !linked.has(id)));
  warn('설계서에 없는 항목', [...new Set((req + arch).match(/\b(?:TD|DEC)-\d\d\b/g))].filter(id => !tdd.includes(id)));
}
