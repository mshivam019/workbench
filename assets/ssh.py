"""Managed SSH settings. Requests enter on stdin; managed stdout is one JSON object.

The separate `serve` mode is owned by SshService; loss of its control pipe stops
sshd and its PRoot, including connections. `connect ID` is a real terminal CLI.
"""
import base64
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import select
import shlex
import signal
import socket
import subprocess
import sys
import tempfile
import time

HOME = Path('/root')
BASE = HOME / '.local/share/workbench/ssh'
SETTINGS = BASE / 'settings.json'
IDENTITY = HOME / '.ssh/workbench_ed25519'
AUTHORIZED = BASE / 'authorized_keys'
KNOWN = BASE / 'known_hosts'
SERVER = BASE / 'server.json'
CONFIG = BASE / 'sshd_config'
HELPER = '/root/.local/share/workbench/ssh.py'


def initialize():
    BASE.mkdir(parents=True, exist_ok=True, mode=0o700)
    BASE.chmod(0o700)
    (HOME / '.ssh').mkdir(exist_ok=True, mode=0o700)
    (HOME / '.ssh').chmod(0o700)


def atomic(path, value, mode=0o600):
    fd, name = tempfile.mkstemp(dir=path.parent, prefix='.' + path.name)
    try:
        os.fchmod(fd, mode)
        with os.fdopen(fd, 'w') as target:
            target.write(value)
            target.flush()
            os.fsync(target.fileno())
        os.replace(name, path)
    finally:
        if os.path.exists(name):
            os.unlink(name)


def run(args, input=None):
    result = subprocess.run(args, input=input, text=True, capture_output=True)
    if result.returncode:
        # Do not echo input, private key contents or account hashes.
        raise ValueError('SSH command failed: ' + Path(args[0]).name + '.')
    return result.stdout.strip()


def settings():
    if SETTINGS.exists():
        return json.loads(SETTINGS.read_text())
    return {'client': True, 'hosts': [], 'port': 8022, 'lan': False, 'password': False}


def save(value):
    atomic(SETTINGS, json.dumps(value))


def port(value):
    number = int(value)
    if not 1024 <= number <= 65535:
        raise ValueError('Choose an unprivileged port from 1024 to 65535.')
    return number


def process_stat(pid):
    try:
        raw = Path(f'/proc/{int(pid)}/stat').read_text()
        return raw[raw.rfind(')') + 2:].split()
    except (OSError, ValueError):
        return []


def start_time(pid):
    fields = process_stat(pid)
    return fields[19] if len(fields) > 19 and fields[0] not in ('Z', 'X') else ''


def process_live(record):
    return bool(record.get('pid') and record.get('start') and start_time(record['pid']) == record['start'])


def owner_live(record):
    pid, expected = record.get('owner'), record.get('ownerStart')
    if not pid or not expected or start_time(pid) != expected:
        return False
    try:
        command = Path(f'/proc/{pid}/cmdline').read_bytes().split(b'\0')[0].decode()
        return Path(command).name in ('libproot.so', 'proot')
    except (OSError, UnicodeError):
        return False


def stop_owner(record):
    if not owner_live(record):
        return
    # A pidfd closes the check/signal PID-reuse race on kernels that support it.
    if hasattr(os, 'pidfd_open') and hasattr(signal, 'pidfd_send_signal'):
        try:
            descriptor = os.pidfd_open(record['owner'])
        except OSError:
            pass
        else:
            try:
                if owner_live(record):
                    signal.pidfd_send_signal(descriptor, signal.SIGQUIT)
                return
            except OSError:
                pass
            finally:
                os.close(descriptor)
    if owner_live(record):
        os.kill(record['owner'], signal.SIGQUIT)


def supervisor_live(record):
    return bool(owner_live(record) and record.get('supervisorStart') and
                start_time(record.get('supervisor', 0)) == record['supervisorStart'])


def listening(record):
    # Android restricts /proc/net. Require the owned sshd's startup acknowledgement
    # plus an SSH key exchange matching this install's key, never just a TCP port.
    if not record.get('ready') or not process_live(record) or not supervisor_live(record):
        return False
    try:
        result = subprocess.run(['ssh-keyscan', '-T', '1', '-t', 'ed25519', '-p',
                                 str(record['port']), '127.0.0.1'],
                                text=True, capture_output=True, timeout=3)
        expected = record['hostKey'].split()
        matched = any(line.split()[1:3] == expected for line in result.stdout.splitlines()
                      if line and not line.startswith('#'))
        return matched and process_live(record) and supervisor_live(record)
    except (OSError, ValueError, KeyError, subprocess.TimeoutExpired):
        return False


def server_state():
    try:
        record = json.loads(SERVER.read_text())
    except (OSError, ValueError):
        return {'running': False, 'listening': False}
    if not process_live(record) and not supervisor_live(record):
        return {'running': False, 'listening': False}
    return {'running': True, 'listening': listening(record), 'port': record['port'], 'lan': record['lan'],
            'password': record['password']}


def public_key(line):
    # A single bare public key, not authorized_keys options or private material.
    parts = line.strip().split()
    if len(parts) < 2 or not re.fullmatch(r'(ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp(?:256|384|521)|sk-ssh-ed25519@openssh.com|sk-ecdsa-sha2-nistp256@openssh.com)', parts[0]):
        raise ValueError('Paste one OpenSSH public key (ssh-ed25519, RSA or ECDSA), never a private key.')
    try:
        blob = base64.b64decode(parts[1], validate=True)
        size = int.from_bytes(blob[:4], 'big')
        if blob[4:4 + size].decode('ascii') != parts[0]:
            raise ValueError()
    except (ValueError, UnicodeError):
        raise ValueError('Invalid public-key encoding.') from None
    normalized = parts[0] + ' ' + parts[1]
    run(['ssh-keygen', '-l', '-f', '/dev/stdin'], normalized + '\n')
    return normalized, ' '.join(parts[2:])[:120]


def keys():
    result = []
    if AUTHORIZED.exists():
        for line in AUTHORIZED.read_text().splitlines():
            if not line.strip():
                continue
            key, comment = public_key(line)
            fingerprint = run(['ssh-keygen', '-lf', '/dev/stdin'], key + '\n')
            result.append({'key': key, 'comment': comment, 'fingerprint': fingerprint})
    return result


def shadow_hash():
    for line in Path('/etc/shadow').read_text().splitlines():
        row = line.split(':')
        if row[0] == 'root':
            return row[1]
    raise ValueError('Debian root account is missing.')


def password_ready(value):
    hashed = shadow_hash()
    return bool(hashed and not hashed.startswith(('!', '*')) and
                hashlib.sha256(hashed.encode()).hexdigest() != value.get('unknownPasswordHash'))


def enable_key_account(value):
    # With UsePAM=no, OpenSSH rejects locked Debian accounts before public-key auth.
    # Install an unpredictable, never-retained password rather than unlocking an
    # old password or introducing an empty/default password. Password auth stays off.
    hashed = shadow_hash()
    if not hashed or hashed.startswith(('!', '*')):
        unknown = secrets.token_urlsafe(64)
        generated = run(['openssl', 'passwd', '-6', '-stdin'], unknown + '\n')
        # Persist the marker first: a crash must never classify this random
        # password as one the user chose.
        value['unknownPasswordHash'] = hashlib.sha256(generated.encode()).hexdigest()
        save(value)
        run(['chpasswd', '-e'], 'root:' + generated + '\n')


def state():
    value = settings()
    identity = ''
    identity_fingerprint = ''
    if IDENTITY.exists():
        identity = run(['ssh-keygen', '-y', '-f', str(IDENTITY)])
        identity_fingerprint = run(['ssh-keygen', '-lf', '/dev/stdin'], identity + '\n')
    host_keys = []
    for path in sorted(Path('/etc/ssh').glob('ssh_host_*_key.pub')):
        host_keys.append({'name': path.name, 'publicKey': path.read_text().strip(),
                          'fingerprint': run(['ssh-keygen', '-lf', str(path)])})
    hosts = []
    for host in value['hosts']:
        row = dict(host)
        query = host['host'] if host['port'] == 22 else f"[{host['host']}]:{host['port']}"
        result = subprocess.run(['ssh-keygen', '-F', query, '-f', str(KNOWN)], capture_output=True, text=True)
        row['verifiedKeys'] = result.stdout.strip() if result.returncode == 0 else ''
        row['verifiedFingerprints'] = run(['ssh-keygen', '-lf', '/dev/stdin'], row['verifiedKeys'] + '\n') if row['verifiedKeys'] else ''
        hosts.append(row)
    return {'client': value['client'], 'hosts': hosts, 'publicKey': identity,
            'identityFingerprint': identity_fingerprint, 'authorizedKeys': keys(), 'hostKeys': host_keys,
            'port': value['port'], 'lan': value['lan'], 'password': value['password'],
            'passwordReady': password_ready(value), 'server': server_state(), 'observedAt': int(time.time() * 1000)}


def mutate(request):
    op = request['op']
    value = settings()
    if op == 'status':
        return state()
    if op == 'stop-server':
        try:
            record = json.loads(SERVER.read_text())
        except (OSError, ValueError):
            return state()
        # Sessions may remain after the listener exits. Stop the recorded PRoot,
        # not just a still-live listener, and never signal a recycled owner PID.
        if owner_live(record):
            stop_owner(record)
            deadline = time.monotonic() + 5
            while owner_live(record) and time.monotonic() < deadline:
                time.sleep(0.1)
        if owner_live(record) or process_live(record):
            raise ValueError('SSH shutdown is not yet confirmed.')
        return state()
    if op == 'client':
        value['client'] = request['enabled'] is True
    elif op == 'generate-key':
        if not value['client']:
            raise ValueError('Enable managed outgoing SSH first.')
        if IDENTITY.exists():
            raise ValueError('A managed key already exists. Its private key will not be overwritten.')
        run(['ssh-keygen', '-q', '-t', 'ed25519', '-N', '', '-C', 'Workbench', '-f', str(IDENTITY)])
    elif op == 'save-host':
        host = str(request['host']).strip()
        user = str(request['user']).strip()
        if not host or len(host) > 253 or not re.fullmatch(r'[A-Za-z0-9._:%-]+', host) or host.startswith('-'):
            raise ValueError('Enter a hostname or IP address, without a scheme, spaces or SSH options.')
        if not re.fullmatch(r'[A-Za-z_][A-Za-z0-9_.-]{0,63}', user):
            raise ValueError('Enter the remote account name.')
        number = int(request.get('port', 22))
        if not 1 <= number <= 65535:
            raise ValueError('Remote port must be from 1 to 65535.')
        key = str(request.get('identity', 'managed'))
        if key != 'managed':
            path = Path(key).expanduser()
            if not path.is_absolute() or not path.is_file() or path.name.endswith('.pub'):
                raise ValueError('Choose an existing private-key path inside Debian, not a public key.')
            key = str(path)
        identity = str(request.get('id', '')) or secrets.token_hex(8)
        if not re.fullmatch('[0-9a-f]{16}', identity):
            raise ValueError('Invalid saved host ID.')
        value['hosts'] = [item for item in value['hosts'] if item['id'] != identity]
        value['hosts'].append({'id': identity, 'host': host, 'user': user, 'port': number, 'identity': key})
    elif op == 'delete-host':
        value['hosts'] = [item for item in value['hosts'] if item['id'] != request['id']]
    elif op == 'forget-host-key':
        host = next(item for item in value['hosts'] if item['id'] == request['id'])
        query = host['host'] if host['port'] == 22 else f"[{host['host']}]:{host['port']}"
        if KNOWN.exists():
            run(['ssh-keygen', '-R', query, '-f', str(KNOWN)])
    elif op == 'authorize':
        if len(str(request.get('publicKey', ''))) > 16384:
            raise ValueError('Public key is too large.')
        key, comment = public_key(request['publicKey'])
        existing = keys()
        if key not in [item['key'] for item in existing]:
            atomic(AUTHORIZED, ''.join(item['key'] + (' ' + item['comment'] if item['comment'] else '') + '\n' for item in existing) + key + (' ' + comment if comment else '') + '\n')
    elif op == 'remove-authorized':
        remaining = [item for item in keys() if item['key'] != request['key']]
        atomic(AUTHORIZED, ''.join(item['key'] + (' ' + item['comment'] if item['comment'] else '') + '\n' for item in remaining))
    elif op == 'server-settings':
        if server_state()['running']:
            raise ValueError('Stop the server before changing its listener or authentication settings.')
        lan = request.get('lan', False) is True
        if lan and request.get('lanConsent') is not True:
            raise ValueError('LAN access requires explicit consent.')
        password = request.get('password', False) is True
        if password and not password_ready(value):
            raise ValueError('Set a Debian root password with the password terminal first, then refresh.')
        value.update(port=port(request.get('port', 8022)), lan=lan, password=password)
    else:
        raise ValueError('Unknown SSH operation.')
    save(value)
    return state()


def connect(identity):
    value = settings()
    if not value['client']:
        raise ValueError('Managed outgoing SSH is off. Enable it in Workbench SSH settings.')
    host = next((item for item in value['hosts'] if item['id'] == identity), None)
    if host is None:
        raise ValueError('Saved SSH host no longer exists.')
    key = str(IDENTITY) if host['identity'] == 'managed' else host['identity']
    if not Path(key).is_file():
        raise ValueError('Generate the managed key or select an existing private key first.')
    print('Verify the remote SHA256 fingerprint with its owner before answering yes.\n'
          'Private keys stay in Debian. Exit the remote shell to disconnect.', flush=True)
    os.execv('/usr/bin/ssh', ['ssh', '-F', '/dev/null', '-o', 'StrictHostKeyChecking=ask',
              '-o', 'UserKnownHostsFile=' + str(KNOWN), '-o', 'GlobalKnownHostsFile=/dev/null',
              '-o', 'IdentitiesOnly=yes', '-o', 'ForwardAgent=no', '-o', 'ClearAllForwardings=yes',
              '-i', key, '-p', str(host['port']), '-l', host['user'], '--', host['host']])


def proot_owner():
    pid = os.getppid()
    for _ in range(12):
        try:
            cmd = Path(f'/proc/{pid}/cmdline').read_bytes().split(b'\0')[0].decode()
            if Path(cmd).name in ('libproot.so', 'proot'):
                return pid, start_time(pid)
            raw = Path(f'/proc/{pid}/stat').read_text()
            pid = int(raw[raw.rfind(')') + 2:].split()[1])
        except (OSError, ValueError, IndexError):
            break
    raise ValueError('The managed SSH server must run inside Workbench PRoot.')


def serve():
    # This lock remains held by the supervisor, not a daemon that can resurrect.
    lock = open(BASE / 'server.lock', 'a+')
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise ValueError('The SSH server already has an owner.') from None
    settings_lock = open(BASE / 'settings.lock', 'a+')
    fcntl.flock(settings_lock, fcntl.LOCK_EX)
    value = settings()
    if not value['password'] and not keys():
        raise ValueError('Import an authorized public key before starting the key-only server.')
    if value['password'] and not password_ready(value):
        raise ValueError('Password login is selected but no user-set password is available.')
    owner, owner_start = proot_owner()
    # Publish owner identity before setup so Android can stop a pending start.
    print(json.dumps({'prootPid': owner, 'prootStart': owner_start}), flush=True)
    enable_key_account(value)
    run(['ssh-keygen', '-A'])
    Path('/run/sshd').mkdir(parents=True, exist_ok=True)
    address = '0.0.0.0' if value['lan'] else '127.0.0.1'
    lines = ['Port ' + str(value['port']), 'ListenAddress ' + address,
             'PidFile ' + str(BASE / 'sshd.pid'), 'AuthorizedKeysFile ' + str(AUTHORIZED),
             'HostKey /etc/ssh/ssh_host_ed25519_key', 'HostKey /etc/ssh/ssh_host_rsa_key',
             'PermitRootLogin ' + ('yes' if value['password'] else 'prohibit-password'),
             'PasswordAuthentication ' + ('yes' if value['password'] else 'no'),
             'AuthenticationMethods ' + ('any' if value['password'] else 'publickey'),
             'PubkeyAuthentication yes', 'PermitEmptyPasswords no', 'KbdInteractiveAuthentication no',
             'UsePAM no', 'StrictModes yes', 'AllowUsers root', 'AllowTcpForwarding no',
             'AllowAgentForwarding no', 'X11Forwarding no', 'PermitTunnel no', 'GatewayPorts no',
             'LoginGraceTime 30', 'MaxAuthTries 3', 'PrintMotd no', 'LogLevel INFO',
             'Subsystem sftp internal-sftp']
    atomic(CONFIG, '\n'.join(lines) + '\n')
    run(['/usr/sbin/sshd', '-t', '-f', str(CONFIG)])
    host_key = ' '.join(run(['ssh-keygen', '-y', '-f', '/etc/ssh/ssh_host_ed25519_key']).split()[:2])
    daemon = None
    try:
        daemon = subprocess.Popen(['/usr/sbin/sshd', '-D', '-e', '-f', str(CONFIG)],
                                  stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                  stderr=subprocess.PIPE, start_new_session=True)
        record = {'owner': owner, 'ownerStart': owner_start}
        os.set_blocking(daemon.stderr.fileno(), False)
        record = {'pid': daemon.pid, 'start': start_time(daemon.pid), 'port': value['port'],
                  'lan': value['lan'], 'password': value['password'], 'owner': owner, 'ownerStart': owner_start,
                  'supervisor': os.getpid(), 'supervisorStart': start_time(os.getpid()),
                  'hostKey': host_key, 'ready': False}
        atomic(SERVER, json.dumps(record))
        settings_lock.close()
        deadline = time.monotonic() + 12
        startup = b''
        acknowledgement = f'Server listening on {address} port {value["port"]}.'.encode()
        while not record['ready']:
            if daemon.poll() is not None:
                raise ValueError('SSH listener failed. Check the selected port and server configuration.')
            if time.monotonic() > deadline:
                raise ValueError('Could not confirm the owned SSH listener.')
            readable, _, _ = select.select([daemon.stderr], [], [], 0.1)
            if readable:
                startup += os.read(daemon.stderr.fileno(), 8192)
                if acknowledgement in startup.splitlines():
                    record['ready'] = True
                elif len(startup) > 16384:
                    raise ValueError('SSH listener did not acknowledge startup.')
        atomic(SERVER, json.dumps(record))
        if not listening(record):
            raise ValueError('SSH listener host-key verification failed.')
        print(json.dumps(dict(server_state(), prootPid=owner, prootStart=owner_start)), flush=True)
        last_ping = time.monotonic()
        control = b''
        while daemon.poll() is None:
            ready, _, _ = select.select([sys.stdin, daemon.stderr], [], [], 1)
            if daemon.stderr in ready:
                # Discard login diagnostics instead of retaining credentials or
                # growing a logfile indefinitely under remote connection attempts.
                os.read(daemon.stderr.fileno(), 8192)
            if sys.stdin in ready:
                chunk = os.read(sys.stdin.fileno(), 1024)
                if not chunk:
                    break
                control += chunk
                commands = control.split(b'\n')
                control = commands.pop()
                if len(control) > 16 or any(command != b'ping' for command in commands):
                    break
                if commands:
                    last_ping = time.monotonic()
            if time.monotonic() - last_ping > 8:
                break
    finally:
        if daemon is not None:
            # Popen retains an unreaped child's PID. Do not kill a process group
            # after poll()/wait() has reaped its leader; that PID can be reused.
            if daemon.poll() is None:
                daemon.terminate()
                try:
                    daemon.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    daemon.kill()
                    daemon.wait()
            daemon.stderr.close()
            # Keep the identity record until its owner is gone; a listener exit
            # alone does not prove all established SSH sessions have ended.
            if owner_live({'owner': owner, 'ownerStart': owner_start}):
                stop_owner({'owner': owner, 'ownerStart': owner_start})


def main():
    initialize()
    if len(sys.argv) > 1:
        if sys.argv[1] == 'connect' and len(sys.argv) == 3:
            connect(sys.argv[2])
            return
        if sys.argv[1] == 'serve' and len(sys.argv) == 2:
            serve()
            return
        raise ValueError('Unknown SSH terminal command.')
    with open(BASE / 'settings.lock', 'a+') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        request = json.load(sys.stdin)
        print(json.dumps(mutate(request)))


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, KeyError, StopIteration) as error:
        print('SSH: ' + str(error), file=sys.stderr)
        sys.exit(1)
