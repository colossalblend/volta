import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from zipfile import ZipFile

from verify import abis, asset, geo, identity, pins, reports, temp, verify

app = Path('app')
reference = temp / 'previous.apk'
native = ('libgojni.so', 'libhev-socks5-tunnel.so', 'libopenflux.so', 'libvoltaproxy.so')
code = 240 + int(os.environ['GITHUB_RUN_NUMBER'])
version = f'1.1.{code - 100}'
sha = os.environ['GITHUB_SHA']
reports.mkdir(exist_ok=True)


def download(url, dest, digest):
    subprocess.run(['curl', '-fsSL', '--retry', '3', '-o', dest, url], check=True)
    verify(dest, digest)


if sys.argv[1] == 'prepare':
    download('https://github.com/colossalblend/volta/releases/download/apk-main/volta-6dcb3e0-universal.apk',
             reference, '673790c18ccb75cf51e886a176d38060862768d52ac30a0a0a70d0364480b92d')
    download(pins['ANDROID_AAR_URL'], app / 'libs/libv2ray.aar', pins['ANDROID_AAR_SHA256'])
    with open(os.environ['GITHUB_ENV'], 'a', encoding='utf-8') as env:
        print('VOLTA_XRAY_TAG=' + pins['XRAY_TAG'], file=env)
    with ZipFile(reference) as old:
        for abi in abis:
            for name in ('libopenflux.so', 'libvoltaproxy.so'):
                (app / 'src/main/jniLibs' / abi / name).write_bytes(old.read(f'lib/{abi}/{name}'))
elif sys.argv[1] == 'package':
    signer, old_code, old_version = identity(reference)
    if (old_code, old_version) != (231, '1.1.131'):
        raise SystemExit('Wrong reference build')
    tested = temp / 'tested'
    tested.mkdir()
    files = []
    with ZipFile(reference) as old:
        for label in (*abis, 'universal', 'arm64-v8a-debug'):
            abi = label.removesuffix('-debug')
            variant = 'debug' if label.endswith('-debug') else 'release'
            apk = app / f'build/outputs/apk/github/{variant}/app-github-{abi}-{variant}.apk'
            if identity(apk) != (signer, code, version):
                raise SystemExit(f'Signer or version mismatch: {label}')
            paths = [f'assets/{n}' for n in geo]
            for arch in (abis if abi == 'universal' else [abi]):
                paths.extend(f'lib/{arch}/{n}' for n in native)
            with ZipFile(apk) as new:
                for path in paths:
                    if new.read(path) != old.read(path):
                        raise SystemExit(f'Recovery mismatch: {label} {path}')
            dest = tested / f'volta-{sha}-{label}.apk'
            shutil.copyfile(apk, dest)
            files.append(dict(abi=label, **asset(dest)))
    manifest = dict(versionCode=code, versionName=version, tag='apk-main', branch=os.environ['GITHUB_REF_NAME'],
                    commit=sha, xray=pins['XRAY_GO_VERSION'], apks=files)
    (tested / 'update.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
