#!/usr/bin/env node
// 离线核验：node tools/central.mjs prepare QuanhuZeYu/Qz-UILib-Core <tag> <maven.zip>
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { appendFileSync, createReadStream, createWriteStream, mkdtempSync, openAsBlob, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { setTimeout as delay } from 'node:timers/promises';

const group = 'asia.quanhuzeyu.uilib';
// 与 gradle/publishing.gradle 的 Central production publication 一致。只从固定坐标构造文件名。
const publications = new Map([
    ['QuanhuZeYu/Qz-UILib-Core', ['core']],
    ['QuanhuZeYu/Qz-UILib-Platform', [
        'font-adapter', 'gl-renderer', 'lwjgl2-adapter', 'lwjgl3-adapter', 'media-adapter', 'desktop'
    ]]
]);
const [command, localRepo, localTag, archive] = process.argv.slice(2);
const offline = command === 'prepare';
const env = process.env;
const repo = offline ? localRepo : env.GITHUB_REPOSITORY;
const tag = offline ? localTag : env.INPUT_TAG;
const version = tag?.replace(/^v/, '');
const modules = publications.get(repo);
const id = env.DEPLOYMENT_ID;
const statusOnly = env.INPUT_CONFIRM === `STATUS ${tag}`;
const uuid = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/i;

function check(ok, message) {
    if (!ok) throw new Error(message);
}

function safeMessage(message) {
    if (!offline) {
        const credentials = `${env.CENTRAL_USERNAME}:${env.CENTRAL_PASSWORD}`;
        const sensitive = [Buffer.from(credentials).toString('base64'), env.CENTRAL_USERNAME, env.CENTRAL_PASSWORD,
            env.GH_TOKEN, env.SIGNING_IN_MEMORY_KEY, env.SIGNING_IN_MEMORY_KEY_PASSWORD, env.SIGNING_IN_MEMORY_KEY_ID];
        for (const value of sensitive.filter(Boolean)) {
            message = message.replaceAll(value, '***');
        }
    }
    return message.replace(/[\r\n]+/g, ' ').slice(0, 4000);
}

function note(line) {
    console.log(line);
    if (!offline && env.GITHUB_STEP_SUMMARY) {
        appendFileSync(env.GITHUB_STEP_SUMMARY, '    ' + line + '\n');
    }
}

function artifacts() {
    return modules.flatMap(name => {
        const suffixes = ['.pom', '.jar', '-sources.jar', '-javadoc.jar'];
        suffixes.push(name === 'desktop' ? '-desktop-dist.zip' : '-java8.jar');
        if (name === 'core') suffixes.push('-development.jar', '-development-java8.jar');
        const base = `${group.replaceAll('.', '/')}/${name}/${version}/${name}-${version}`;
        return suffixes.map(suffix => base + suffix);
    });
}

async function digest(file) {
    const hash = createHash('sha256');
    for await (const bytes of createReadStream(file)) hash.update(bytes);
    return hash.digest('hex');
}

// 用 runner 自带的标准库解析 ZIP 和 XML；不解包任意路径，不执行资产内的代码。
const select = `
from pathlib import Path
from zipfile import ZipFile
from xml.etree import ElementTree
import hashlib, json, sys

source, destination, group, version = sys.argv[1:]
with ZipFile(source) as archive:
    names = archive.namelist()
    if len(names) != len(set(names)):
        sys.exit('Maven ZIP 含重名条目')
    for name in json.load(sys.stdin):
        data = archive.read(name)
        if not data:
            sys.exit('空附件：' + name)
        if name.endswith('.pom'):
            pom = ElementTree.fromstring(data)
            gav = [pom.findtext('{*}' + key) for key in ('groupId', 'artifactId', 'version')]
            if gav != [group, name.split('/')[-3], version]:
                sys.exit('POM 坐标不符：' + name)
        target = Path(destination, name)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        for algorithm in ['md5', 'sha1', 'sha256', 'sha512']:
            sidecar = name + '.' + algorithm
            checksum = hashlib.new(algorithm, data).hexdigest()
            if archive.read(sidecar).decode().strip() != checksum:
                sys.exit('附件校验失败：' + sidecar)
            Path(destination, sidecar).write_text(checksum)
`;

function prepare(source, directory) {
    const files = artifacts();
    const python = process.platform === 'win32' ? 'python' : 'python3';
    const result = spawnSync(python, ['-I', '-c', select, source, directory, group, version], {
        input: JSON.stringify(files), encoding: 'utf8'
    });
    if (result.error) throw result.error;
    check(result.status === 0, result.stderr.trim());
    for (const file of files) note('附件：' + file);
    note(`已核验 ${modules.length} 个生产模块、${files.length} 个附件及其校验和`);
}

async function github(route) {
    const response = await fetch(`https://api.github.com/repos/${repo}/${route}`, {
        headers: { Authorization: `Bearer ${env.GH_TOKEN}` },
        signal: AbortSignal.timeout(30000)
    });
    check(response.ok, `GitHub ${route} HTTP ${response.status}`);
    return response.json();
}

async function releaseAsset() {
    const ref = await github(`git/ref/tags/${tag}`);
    check(ref.ref === `refs/tags/${tag}` && ref.object.type === 'tag', '必须使用精确附注标签');
    const annotation = await github(`git/tags/${ref.object.sha}`);
    const commit = annotation.object.sha;
    check(annotation.tag === tag && annotation.sha === ref.object.sha
        && annotation.object.type === 'commit' && /^[a-f0-9]{40}$/.test(commit), '标签未直接指向发布提交');
    const release = await github(`releases/tags/${tag}`);
    check(!release.draft && release.published_at && release.tag_name === tag, '同标签 Release 尚未公开');
    // 已存在的 tag 创建 Release 时，GitHub 可保留默认分支名而不是提交 SHA。
    if (/^[a-f0-9]{40}$/i.test(release.target_commitish)) {
        check(release.target_commitish === commit, 'Release 与附注标签提交不一致');
    }
    const name = `${repo.split('/')[1].toLowerCase()}-${version}-maven.zip`;
    const matches = release.assets.filter(asset => asset.name === name);
    const asset = matches[0];
    check(matches.length === 1 && asset.state === 'uploaded' && /^sha256:[a-f0-9]{64}$/.test(asset.digest),
        `缺少唯一、完整且带 SHA-256 的 ${name}`);
    note(`${repo} ${tag}：标签 ${annotation.sha}，提交 ${commit}，${name} ${asset.digest}`);
    return { commit, annotation: annotation.sha, id: asset.id, digest: asset.digest, name };
}

function bundleFiles() {
    return artifacts().flatMap(file => ['', '.md5', '.sha1', '.sha256', '.sha512'].map(ext => file + ext));
}

async function manifest(directory) {
    const hash = createHash('sha256');
    for (const name of bundleFiles()) {
        hash.update(name);
        hash.update(await digest(join(directory, name)));
    }
    return hash.digest('hex');
}

async function verify(directory) {
    // 只读诊断按原部署 ID 工作，不依赖另一个渠道仍然可用。
    if (statusOnly) return;
    const asset = await releaseAsset();
    if (id) return;
    check(env.GITHUB_RUN_ATTEMPT === '1', '禁止重跑上传；先核对 Portal，已有部署请填写 ID');
    const url = `https://github.com/${repo}/releases/download/${tag}/${asset.name}`;
    const response = await fetch(url, { signal: AbortSignal.timeout(300000) });
    check(response.ok, `下载 Maven ZIP 失败 HTTP ${response.status}`);
    const source = join(env.RUNNER_TEMP, asset.name);
    await pipeline(response.body, createWriteStream(source));
    check('sha256:' + await digest(source) === asset.digest, '资产 SHA-256 不符');
    prepare(source, directory);
    check(JSON.stringify(await releaseAsset()) === JSON.stringify(asset), '核验期间发布来源已变更');
    appendFileSync(env.GITHUB_OUTPUT, `sha256=${await manifest(directory)}\n`);
}

async function alreadyPublished() {
    const found = [];
    for (const name of modules) {
        const path = `${group.replaceAll('.', '/')}/${name}/${version}/${name}-${version}.pom`;
        const response = await fetch(`https://repo.maven.apache.org/maven2/${path}`, {
            method: 'HEAD', signal: AbortSignal.timeout(30000)
        });
        if (response.ok) found.push(name);
        else check(response.status === 404, `检查公开坐标 ${name} HTTP ${response.status}，停止上传`);
    }
    if (!found.length) return false;
    check(found.length === modules.length, '仅部分坐标已公开，停止上传：' + found.join(', '));
    note(`${version} 全部生产坐标已公开，不重复上传`);
    return true;
}

function sign(directory) {
    const key = env.SIGNING_IN_MEMORY_KEY;
    check(key, '签名密钥未配置');
    const home = mkdtempSync(join(env.RUNNER_TEMP, 'gnupg-'));
    const options = { cwd: directory, env: { PATH: env.PATH, GNUPGHOME: home } };
    function gpg(args, input) {
        const result = spawnSync('gpg', ['--batch', '--no-tty', ...args], { ...options, input });
        check(result.status === 0, 'GPG 操作失败，请检查签名密钥、ID 和口令');
    }
    try {
        gpg(['--import'], key);
        const signer = env.SIGNING_IN_MEMORY_KEY_ID ? ['--local-user', env.SIGNING_IN_MEMORY_KEY_ID] : [];
        for (const name of artifacts()) {
            gpg([...signer, '--pinentry-mode', 'loopback', '--passphrase-fd', '0',
                '--armor', '--detach-sign', name], (env.SIGNING_IN_MEMORY_KEY_PASSWORD || '') + '\n');
        }
    } finally {
        spawnSync('gpgconf', ['--kill', 'gpg-agent'], options);
        rmSync(home, { recursive: true, force: true });
    }
    // zip 默认会更新既有归档。使用全新目录，避免混入历史条目。
    const zip = join(mkdtempSync(join(env.RUNNER_TEMP, 'bundle-')), 'central.zip');
    const files = [...bundleFiles(), ...artifacts().map(name => name + '.asc')];
    const result = spawnSync('zip', ['-q', '-0', zip, ...files], options);
    check(result.status === 0, 'Central 签名包生成失败');
    return zip;
}

async function central(route, body) {
    const token = Buffer.from(`${env.CENTRAL_USERNAME}:${env.CENTRAL_PASSWORD}`).toString('base64');
    const response = await fetch(`https://central.sonatype.com/api/v1/publisher/${route}`, {
        method: 'POST', headers: { Authorization: `Bearer ${token}` }, body, redirect: 'error',
        signal: AbortSignal.timeout(body ? 300000 : 30000)
    });
    const text = await response.text();
    const retry = response.headers.get('retry-after');
    const wait = retry ? ` Retry-After: ${retry}` : '';
    check(response.ok, `Central ${route} HTTP ${response.status}${wait}：${text}`);
    return text.trim();
}

async function monitor(deploymentId, publish) {
    check(uuid.test(deploymentId), `部署 ID 无效，请在 Portal 核对，不要重复上传：${deploymentId}`);
    note(`deploymentId=${deploymentId}`);
    const expected = modules.map(name => `pkg:maven/${group}/${name}@${version}`);
    const deadline = Date.now() + 30 * 60 * 1000;
    let requested = false;
    let requestFailure;
    let previous;
    while (true) {
        const result = JSON.parse(await central(`status?id=${deploymentId}`));
        check(result.deploymentId === deploymentId, '响应中的部署 ID 不匹配');
        const state = result.deploymentState;
        const purls = [...new Set(result.purls ?? [])];
        if (state !== previous) note(`状态 ${state}：${purls.join(', ')}`);
        previous = state;
        // 查询完成和部署成功是独立结果。发布操作遇到失败状态仍须中止。
        if (statusOnly && state === 'FAILED') {
            note('部署失败，原因见下方。此次仅查询状态。');
            note(safeMessage(JSON.stringify(result.errors ?? result)));
            return;
        }
        check(state !== 'FAILED', `Central 验证或公开失败：${JSON.stringify(result.errors ?? result)}`);
        // Portal 在公开后可省略坐标。只有 VALIDATED 且精确匹配才允许写入。
        if (state === 'VALIDATED' || (purls.length && ['PUBLISHING', 'PUBLISHED'].includes(state))) {
            check(purls.length === expected.length && expected.every(name => purls.includes(name)),
                '部署与本仓生产坐标不匹配');
        }
        if (state === 'PUBLISHED') {
            note(purls.length ? '部署已公开' : '该 ID 已公开；Portal 未返回坐标，结果只对应部署 ID');
            return;
        }
        check(['PENDING', 'VALIDATING', 'VALIDATED', 'PUBLISHING'].includes(state),
            `未知部署状态：${JSON.stringify(result)}`);
        if (statusOnly) return;
        if (requestFailure && state !== 'PUBLISHING') {
            throw new Error(`${requestFailure.message}；部署状态 ${state}，请用 STATUS ${tag} 查询 ${deploymentId}`);
        }
        if (state === 'VALIDATED' && !publish) {
            note(`验证完成，公开需另行指定 deploymentId=${deploymentId}`);
            return;
        }
        if (publish && state === 'VALIDATED' && !requested) {
            // 公开请求可能先返回 HTTP 错误，随后才在部署状态里给出配额等具体原因。只读回一次，绝不重发。
            requested = true;
            try {
                await central(`deployment/${deploymentId}`);
            } catch (error) {
                requestFailure = error;
                continue;
            }
            note('已请求公开，等待最终状态');
        } else if (state === 'PUBLISHING') {
            requested = true;
        }
        check(Date.now() < deadline, `等待 ${state} 超时，用 STATUS ${tag} 和同一 ID 查询，不要重复上传`);
        await delay(30000);
    }
}

async function upload(directory) {
    check(!id && env.GITHUB_RUN_ATTEMPT === '1', '上传需要新的独立调度且不能传入 ID');
    check(await manifest(directory) === env.VERIFIED_SHA256, '签名前附件发生变化');
    if (await alreadyPublished()) return;
    const form = new FormData();
    form.set('bundle', await openAsBlob(sign(directory), { type: 'application/zip' }), 'central.zip');
    const name = `${repo.split('/')[1]}-${version}`;
    note(`单次上传 ${name}；未获得 ID 时请先核对 Portal，切勿自动重传`);
    const deploymentId = await central(`upload?publishingType=USER_MANAGED&name=${name}`, form);
    await monitor(deploymentId, false);
}

async function main() {
    check(modules && /^v?5\.\d+\.\d+(?:[.-](?:alpha|beta|rc)[.-]?\d+)?$/.test(tag), '官方仓或发布标签不匹配');
    if (offline) {
        const directory = mkdtempSync(join(tmpdir(), 'uilib-central-'));
        try {
            prepare(archive, directory);
            note(`签名前清单 SHA-256：${await manifest(directory)}`);
        } finally {
            rmSync(directory, { recursive: true, force: true });
        }
        return;
    }
    check(env.GITHUB_EVENT_NAME === 'workflow_dispatch' && env.GITHUB_REF === 'refs/heads/main',
        '仅允许从 main 手动调度');
    check(env.INPUT_CONFIRM === `PUBLISH ${tag}` || (statusOnly && id), '确认短语不匹配或只查状态缺少部署 ID');
    check(!id || uuid.test(id), 'deploymentId 格式错误');
    const directory = join(env.RUNNER_TEMP, 'production');
    if (command === 'verify') return verify(directory);
    check(env.CENTRAL_USERNAME && env.CENTRAL_PASSWORD, 'Central 发布凭据未配置');
    if (command === 'upload') return upload(directory);
    check(command === 'deployment' && id, '需要指定部署 ID');
    await monitor(id, !statusOnly);
}

try {
    await main();
} catch (error) {
    note('失败：' + safeMessage(error.message));
    process.exitCode = 1;
}
