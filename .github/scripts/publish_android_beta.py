"""Publish the tested Android artifact to the existing rolling prerelease only."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time

REPO = 'colossalblend/volta'
BRANCH = 'work/volta-ping'
TAG = 'apk-main'
RELEASE = 434493376
API = f'repos/{REPO}'
NAME = 'update.json'
ABIS = {'arm64-v8a', 'armeabi-v7a', 'x86_64', 'universal', 'arm64-v8a-debug'}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def gh(*args):
    return subprocess.check_output(['gh', *args], timeout=180)


def assets():
    release = json.loads(gh('api', f'{API}/releases/tags/{TAG}'))
    require(release['id'] == RELEASE and release['tag_name'] == TAG and release['prerelease']
            and not release['draft'] and not release.get('immutable'), 'Unexpected beta release')
    pages = json.loads(gh('api', '--paginate', '--slurp', f'{API}/releases/{RELEASE}/assets?per_page=100'))
    return {item['name']: item for page in pages for item in page}


def download(asset):
    return gh('api', f"{API}/releases/assets/{asset['id']}", '-H', 'Accept: application/octet-stream')


def rename(asset, name):
    gh('api', '-X', 'PATCH', f"{API}/releases/assets/{asset['id']}", '-f', f'name={name}')


def upload(path, digest):
    for attempt in range(3):
        item = assets().get(path.name)
        if item:
            require(item['state'] == 'uploaded' and item['digest'] == 'sha256:' + digest
                    and item['size'] == path.stat().st_size, f'Conflicting asset: {path.name}')
            return item
        try:
            gh('release', 'upload', TAG, '-R', REPO, str(path))
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            time.sleep(3 * (attempt + 1))
    item = assets()[path.name]
    require(item['digest'] == 'sha256:' + digest and item['state'] == 'uploaded', 'Upload failed')
    return item


def current(sha):
    return json.loads(gh('api', f'{API}/git/ref/heads/{BRANCH}'))['object']['sha'] == sha


def main():
    env = os.environ
    require(env['GITHUB_REPOSITORY'] == REPO and env['GITHUB_REF'] == f'refs/heads/{BRANCH}'
            and env['GITHUB_EVENT_NAME'] == 'push', 'Unexpected workflow context')
    sha = env['GITHUB_SHA']
    directory = Path(env['RUNNER_TEMP']) / 'tested'
    raw = (directory / NAME).read_bytes()
    data = json.loads(raw)
    code = 240 + int(env['GITHUB_RUN_NUMBER'])
    require(data['commit'] == sha and data['branch'] == BRANCH and data['tag'] == TAG
            and data['versionCode'] == code and data['versionName'] == f'1.1.{code - 100}'
            and data['xray'] == 'v1.260327.1-0.20261031132019-a4a3dff5b20c', 'Invalid build metadata')
    files = data['apks']
    require(len(files) == len(ABIS) and {a['abi'] for a in files} == ABIS, 'Incomplete APK set')
    for apk in files:
        require(apk['name'] == f"volta-{sha}-{apk['abi']}.apk", 'Unexpected APK name')
        path = directory / apk['name']
        with path.open('rb') as stream:
            require(path.stat().st_size == apk['size'] and hashlib.file_digest(stream, 'sha256').hexdigest()
                    == apk['sha256'], f'Bad artifact: {path.name}')

    old = assets()[NAME]
    previous = download(old)
    info = json.loads(previous)
    require(info['tag'] == TAG and old['digest'] == 'sha256:' + hashlib.sha256(previous).hexdigest(),
            'Invalid previous manifest')
    if info['versionCode'] >= code or not current(sha):
        print('Already published or superseded; leaving OTA unchanged')
        return
    for apk in files:
        upload(directory / apk['name'], apk['sha256'])
    staged = directory / f'android-{code}-{sha}.json'
    staged.write_bytes(raw)
    new = upload(staged, hashlib.sha256(raw).hexdigest())
    require(download(new) == raw, 'Staged manifest mismatch')
    live = assets()
    require(live[NAME]['id'] == old['id'] and all(live[a['name']]['digest'] == 'sha256:' + a['sha256']
            for a in files), 'Release changed during upload')
    if not current(sha):
        print('Superseded during upload; leaving OTA unchanged')
        return

    # Keep the previous manifest on GitHub. Only two metadata requests in the switchover.
    try:
        rename(old, f"android-backup-{info['versionCode']}-{old['id']}.json")
        rename(new, NAME)
        published = assets()[NAME]
        require(published['id'] == new['id'] and download(published) == raw, 'OTA verification failed')
    except Exception:
        for attempt in range(3):
            try:
                active = assets().get(NAME)
                if active and active['id'] == new['id']:
                    rename(new, staged.name)
                    active = None
                if not active:
                    rename(old, NAME)
                require(assets()[NAME]['id'] == old['id'], 'Unexpected active manifest')
                break
            except Exception:
                if attempt == 2:
                    raise
                time.sleep(3)
        raise
    print(f"Published and verified {TAG} Android {data['versionName']} ({code}), {len(files)} APKs")


if __name__ == '__main__':
    main()
