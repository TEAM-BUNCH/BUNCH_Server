"""Publish a complete snapshot atomically. No request can trigger Docker or SQL."""
import hashlib
import os
import re
import subprocess
import time
from pathlib import Path

STATE = Path("/var/lib/bunch-db-metrics")
DAILY = Path("/home/bunch/db/backups/daily")


HELP = {
    "cpu_percent": "Host CPU busy percentage over one second.",
    "memory_percent": "Host RAM percentage excluding available memory.",
    "disk_percent": "Root filesystem percentage unavailable to normal users.",
    "postgres_up": "Read-only bunch database query succeeded.",
    "redis_up": "Redis INFO memory succeeded.",
    "connections": "Client connections across the cluster excluding this probe.",
    "max_connections": "Configured PostgreSQL connection limit.",
    "size_bytes": "Size of the bunch database in bytes.",
    "redis_memory_bytes": "Memory allocated by Redis in bytes.",
    "backup_failed": "Backup failure or invalid pair pending a fresh valid archive.",
    "backup_timer_active": "Backup systemd timer is active.",
    "backup_last_success_seconds": "Unix timestamp of newest verified archive or zero.",
    "backup_last_failure_seconds": "Unix timestamp of last observed backup failure or zero.",
    "collected_seconds": "Unix timestamp of snapshot completion.",
}


def run(*args):
    return subprocess.check_output(args, timeout=5, stderr=subprocess.DEVNULL, text=True).strip()


def cpu():
    def sample():
        with open("/proc/stat") as stream:
            values = list(map(int, stream.readline().split()[1:9]))
        return sum(values), values[3] + values[4]

    total, idle = sample()
    time.sleep(1)
    end, rest = sample()
    return 100 * (1 - (rest - idle) / (end - total))


def host():
    memory = {}
    for line in Path("/proc/meminfo").read_text().splitlines():
        key, value, *_ = line.split()
        memory[key.rstrip(":")] = int(value)
    disk = os.statvfs("/")
    return dict(cpu_percent=cpu(),
                memory_percent=100 * (1 - memory["MemAvailable"] / memory["MemTotal"]),
                disk_percent=100 * (1 - disk.f_bavail / disk.f_blocks))


def postgres():
    sql = """SELECT count(*), current_setting('max_connections')::int,
                    pg_database_size(current_database())
             FROM pg_stat_activity
             WHERE backend_type='client backend' AND pid<>pg_backend_pid()"""
    output = run("docker", "exec", "bunch-db-postgres-1", "sh", "-ec",
                 'export PGPASSWORD="$POSTGRES_PASSWORD" PGOPTIONS="-c default_transaction_read_only=on -c statement_timeout=3000"; '
                 'exec psql -XAtqw -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d bunch -c "$1"',
                 "sh", sql)
    connections, maximum, size = map(int, output.split("|"))
    return dict(postgres_up=1, connections=connections, max_connections=maximum, size_bytes=size)


def redis():
    info = run("docker", "exec", "bunch-db-redis-1", "sh", "-ec",
               'export REDISCLI_AUTH="$REDIS_PASSWORD"; exec redis-cli --raw INFO memory')
    return dict(redis_up=1, redis_memory_bytes=int(dict(
        line.split(":", 1) for line in info.splitlines() if ":" in line)["used_memory"]))


def checksum(archive, manifest):
    # Cache only the last verified pair. ctime also changes on in-place edits.
    cache = STATE / "verified"
    stats = [path.stat() for path in (archive, manifest)]
    identity = repr([(st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)
                     for st in stats])
    if cache.exists() and cache.read_text() == identity:
        return True
    with archive.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if manifest.read_text().strip() != f"{digest}  {archive.name}":
        return False
    cache.write_text(identity)
    return True


def latest(directory):
    names = sorted({p.name.removesuffix(".sha256") for p in directory.glob("bunch-*")
                    if re.fullmatch(r"bunch-\d{8}T\d{6}Z\.dump\.cms(?:\.sha256)?", p.name)})
    if not names:
        return 0, False
    # Never silently fall back to an older archive when the newest pair is broken.
    for name in reversed(names):
        archive = directory / name
        manifest = directory / (name + ".sha256")
        try:
            if archive.is_symlink() or manifest.is_symlink() or not archive.stat().st_size:
                continue
            if checksum(archive, manifest):
                return int(archive.stat().st_mtime), name == names[-1]
        except (OSError, UnicodeError):
            continue
    return 0, False


def backup():
    result = dict(backup_failed=1, backup_timer_active=0, backup_last_success_seconds=0)
    last = STATE / "last_failure"
    try:
        result["backup_timer_active"] = int(run(
            "systemctl", "show", "bunch-pg-backup.timer", "-p", "ActiveState", "--value") == "active")
        props = dict(line.split("=", 1) for line in run(
            "systemctl", "show", "bunch-pg-backup.service",
            "-p", "Result,SubState,ActiveState").splitlines())
        timestamp, valid = latest(DAILY)
        result["backup_last_success_seconds"] = timestamp
        retry = props["SubState"].startswith("auto-restart")
        failed = props["Result"] != "success" or props["ActiveState"] == "failed" or retry
        if failed or not valid:
            last.touch()
        elif timestamp >= int(last.stat().st_mtime if last.exists() else 0):
            result["backup_failed"] = 0
    except (OSError, subprocess.SubprocessError, ValueError, KeyError):
        pass
    result["backup_last_failure_seconds"] = int(last.stat().st_mtime) if last.exists() else 0
    return result


def main():
    values = host()
    for name, probe in (("postgres", postgres), ("redis", redis)):
        try:
            values.update(probe())
        except (OSError, subprocess.SubprocessError, ValueError, KeyError):
            values[name + "_up"] = 0
    values.update(backup())
    values["collected_seconds"] = int(time.time())
    tmp = STATE / "metrics.tmp"
    tmp.write_text("".join(f"# HELP bunch_db_{k} {HELP[k]}\n# TYPE bunch_db_{k} gauge\nbunch_db_{k} {v}\n"
                           for k, v in values.items()))
    tmp.replace(STATE / "metrics")


if __name__ == "__main__":
    main()
