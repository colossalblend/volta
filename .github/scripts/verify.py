"""Run from the checkout root on an ephemeral verification runner."""

import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from zipfile import ZipFile


root = Path.cwd()
temp = Path(os.environ['RUNNER_TEMP'])
reports = temp / 'reports'
windows = os.environ['RUNNER_OS'] == 'Windows'
resources = root / 'desktop/resources/windows-x64' if windows else temp / 'core'
core = resources / ('xray.exe' if windows else 'xray')
aar = Path('app/libs/libv2ray.aar')
geo = ('geoip.dat', 'geosite.dat')
pins = dict(line.split('=', 1) for line in Path('app/libs/xray.properties').read_text(
    encoding='utf-8').splitlines() if line and not line.startswith('#'))
commit = Path('openflux/VERSION').read_text().strip()
proxy = root / 'helper/voltaproxy'
upstream = root / 'upstream-openflux'
abis = {'arm64-v8a': ('arm64', 'aarch64-linux-android26'),
        'armeabi-v7a': ('arm', 'armv7a-linux-androideabi26'),
        'x86_64': ('amd64', 'x86_64-linux-android26')}


def report(line):
    print(line, flush=True)
    with (reports / 'components.txt').open('a', encoding='utf-8') as out:
        print(line, file=out)


def verify(path, expected=None, label=None):
    with path.open('rb') as data:
        digest = hashlib.file_digest(data, 'sha256').hexdigest()
    if expected is not None and digest != expected:
        raise SystemExit(f'SHA-256 mismatch: {path.name} ({digest})')
    report(f'{digest}  {label or path.name}')
    return digest


def download(key, dest):
    url = pins[key + '_URL']
    if not url.startswith('https://github.com/') or f"/download/{pins['XRAY_TAG']}/" not in url:
        raise SystemExit(f'Unpinned URL: {key}')
    report(url)
    subprocess.run(['curl', '-fsSL', '--retry', '3', '-o', dest, url], check=True)
    verify(dest, pins[key + '_SHA256'])


def wintun():
    if not windows:
        raise SystemExit('Wintun requires a Windows runner')
    reports.mkdir(exist_ok=True)
    resources.mkdir(parents=True, exist_ok=True)
    verify(core, pins['WINDOWS_EXE_SHA256'])
    url = 'https://www.wintun.net/builds/wintun-0.14.1.zip'
    archive_path = temp / 'wintun.zip'
    report(url)
    subprocess.run(['curl', '-fsS', '--retry', '3', '-o', archive_path, url], check=True)
    verify(archive_path, '07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51')
    with ZipFile(archive_path) as archive:
        (resources / 'wintun.dll').write_bytes(archive.read('wintun/bin/amd64/wintun.dll'))
        (resources / 'LICENSE-Wintun').write_bytes(archive.read('wintun/LICENSE.txt'))
    verify(resources / 'wintun.dll', 'e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce')
    verify(resources / 'LICENSE-Wintun', '183adac21e7d96c508c8fd34d394b7b6708bc81564ad1bad61ab66143a008cd2')


def prepare():
    reports.mkdir(exist_ok=True)
    resources.mkdir(parents=True, exist_ok=True)
    tag = pins['XRAY_TAG']
    if not re.fullmatch(r'v\d+\.\d+\.\d+', tag) or tag != Path('desktop/xray.version').read_text().strip():
        raise SystemExit('Inconsistent Xray versions')
    if not re.fullmatch('[0-9a-f]{40}', commit):
        raise SystemExit('OpenFlux requires a full commit')
    report(f"Volta {os.environ['GITHUB_SHA']} | Xray {tag} | OpenFlux {commit}")
    report(subprocess.check_output(['go', 'version'], text=True).strip())
    report(subprocess.check_output(['java', '-version'], stderr=subprocess.STDOUT, text=True).splitlines()[0])
    project = Path('desktop') if windows else root
    wrapper = project / 'gradle/wrapper/gradle-wrapper.properties'
    report(next(line for line in wrapper.read_text().splitlines() if line.startswith('distributionUrl=')))
    download('ANDROID_AAR', aar)
    with ZipFile(aar) as archive:
        for name in geo:
            (resources / name).write_bytes(archive.read('assets/' + name))
            verify(resources / name)
        for abi in abis:
            check_jni(archive.read(f'jni/{abi}/libgojni.so'), abi)
    archive_path = temp / 'xray.zip'
    download('WINDOWS_ZIP' if windows else 'LINUX_ZIP', archive_path)
    with ZipFile(archive_path) as archive:
        core.write_bytes(archive.read(core.name))
    verify(core, pins['WINDOWS_EXE_SHA256'] if windows else None)
    if windows:
        wintun()
    else:
        core.chmod(0o755)
    version = subprocess.check_output([core, 'version'], text=True).splitlines()[0]
    if version.split()[1] != tag[1:]:
        raise SystemExit(f'Wrong Xray binary: {version}')
    report(version)
    with open(os.environ['GITHUB_ENV'], 'a', encoding='utf-8') as out:
        print(f'VOLTA_XRAY_TAG={tag}', file=out)
        print(f"VOLTA_CONFIG_DUMP={temp / 'configs'}", file=out)
        print(f"VOLTA_VERSION_CODE={100 + int(os.environ['GITHUB_RUN_NUMBER'])}", file=out)
    with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as out:
        print(f'openflux={commit}', file=out)


def check_jni(data, abi):
    marker = f"dep\tgithub.com/xtls/xray-core\t{pins['XRAY_GO_VERSION']}\t{pins['XRAY_GO_SUM']}"
    if marker.encode() not in data:
        raise SystemExit(f'Unexpected Xray Go dependency in {abi}')
    report(f"{abi} Xray {pins['XRAY_GO_VERSION']}")


def helpers():
    actual = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=upstream, text=True).strip()
    if actual != commit:
        raise SystemExit('OpenFlux checkout mismatch')
    mobile = upstream / 'mobile'
    client = mobile / 'cmd/voltaflux'
    client.mkdir(parents=True, exist_ok=True)
    shutil.copy('openflux/voltaflux/main.go', client)
    if windows:
        license_file = next(upstream.glob('LICENSE*'), None)
        if license_file:
            shutil.copy(license_file, resources / 'openflux-LICENSE.txt')
    else:
        ndk = Path(os.environ['ANDROID_HOME']) / 'ndk' / os.environ['NDK_VERSION']
        report(f'NDK {ndk.name}')
    for module, name, target in [(proxy, 'voltaproxy', '.'), (mobile, 'openflux', './cmd/voltaflux')]:
        for abi in (['windows-x64'] if windows else abis):
            env = dict(os.environ, GOOS='windows', GOARCH='amd64', CGO_ENABLED='0')
            output = resources / f'{name}.exe'
            args = ['go', 'build', '-mod=readonly', '-trimpath']
            if not windows:
                arch, triple = abis[abi]
                cc = ndk / 'toolchains/llvm/prebuilt/linux-x86_64/bin' / f'{triple}-clang'
                env.update(GOOS='android', GOARCH=arch, GOARM='7', CGO_ENABLED='1', CC=str(cc))
                args.append('-buildmode=pie')
                output = root / 'app/src/main/jniLibs' / abi / f'lib{name}.so'
                output.parent.mkdir(parents=True, exist_ok=True)
            flags = '-s -w' + (' -checklinkname=0' if name == 'openflux' else '')
            subprocess.run([*args, '-ldflags', flags, '-o', output, target], cwd=module, env=env, check=True)
            verify(output, label=f'{abi}/{output.name}')
            check_helper(output)
        subprocess.run(['go', 'mod', 'verify'], cwd=module, check=True)


def check_helper(binary):
    info = subprocess.check_output(['go', 'version', '-m', binary], text=True)
    if 'voltaproxy' in binary.name:
        for module in ('github.com/amnezia-vpn/amneziawg-go/v3', 'github.com/sagernet/sing-quic'):
            version = next(line.split()[1] for line in (proxy / 'go.mod').read_text().splitlines()
                           if line.strip().startswith(module + ' '))
            if f'dep\t{module}\t{version}\t' not in info:
                raise SystemExit(f'Missing dependency: {module} {version}')
            report(f'{binary.name} {module} {version}')
    elif 'cmd/voltaflux' not in info:
        raise SystemExit('OpenFlux client build info missing')


def configs():
    files = sorted(Path(os.environ['VOLTA_CONFIG_DUMP']).glob('*.json'))
    if not files:
        raise SystemExit('No generated Xray configurations')
    failed = 0
    for path in files:
        result = subprocess.run([core, 'run', '-test', '-c', path], timeout=30,
                                env=dict(os.environ, XRAY_LOCATION_ASSET=str(resources)),
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if result.returncode or b'Configuration OK' not in result.stdout:
            # Only synthetic CoreConfigSamplesTest inputs. Never dump a JSON config or a URL.
            lines = result.stdout.decode('utf-8', errors='replace').splitlines()
            reason = next((line for line in reversed(lines) if line.strip()), 'no diagnostic')
            reason = re.sub(r'\S+://\S+|\S{48,}|[{}].*', '[redacted]', reason)
            print(f'Xray rejected fixture: {path.name} (exit {result.returncode}): {reason[-500:]}')
            failed += 1
    report(f'Xray configs={len(files)} failures={failed}')
    if failed:
        raise SystemExit('Configuration validation failed')


def package():
    tested = temp / 'tested'
    tested.mkdir()
    if windows:
        app = Path('desktop/build/compose/binaries/main/app/Volta')
        verify(app / 'Volta.exe')
        for name in (*geo, 'xray.exe', 'wintun.dll', 'LICENSE-Wintun', 'openflux.exe', 'voltaproxy.exe'):
            packaged, = app.rglob(name)
            verify(packaged, verify(resources / name), f'packaged/{name}')
        archive = shutil.make_archive(str(tested / 'Volta-windows-x64'), 'zip', app.parent, app.name)
        verify(Path(archive))
    else:
        apk, = Path('app/build/outputs/apk/github/debug').glob('*arm64-v8a*.apk')
        with ZipFile(apk) as archive:
            for name in geo:
                if archive.read('assets/' + name) != (resources / name).read_bytes():
                    raise SystemExit(f'Packaged {name} differs from tested asset')
            for name in ('libgojni.so', 'libhev-socks5-tunnel.so', 'libopenflux.so', 'libvoltaproxy.so'):
                binary = temp / name
                binary.write_bytes(archive.read('lib/arm64-v8a/' + name))
                verify(binary, label=f'packaged/{name}')
                if name == 'libgojni.so':
                    check_jni(binary.read_bytes(), 'packaged arm64-v8a')
                elif name in ('libopenflux.so', 'libvoltaproxy.so'):
                    check_helper(binary)
        verify(apk)
        shutil.copy(apk, tested)


if __name__ == '__main__':
    {'prepare': prepare, 'wintun': wintun, 'helpers': helpers, 'configs': configs, 'package': package}[sys.argv[1]]()
