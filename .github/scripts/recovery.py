import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from zipfile import ZipFile

from verify import abis, asset, geo, identity, reports, temp, verify

app = Path('previous/app')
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
    download('https://github.com/2dust/AndroidLibXrayLite/releases/download/v26.10.31/libv2ray.aar',
             app / 'libs/libv2ray.aar', '2efdf731b1ed624eb1cb0d5a4d0aa95c0672e89f9702226d1ba2dc90308630b6')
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
                    commit=sha, xray='v1.260327.1-0.20261031132019-a4a3dff5b20c', apks=files)
    (tested / 'update.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
