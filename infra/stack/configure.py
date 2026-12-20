"""Create one credential set for a new stack. Never overwrite the keys of an existing cluster."""
import base64
import os
from pathlib import Path
import secrets

ROOT = Path(__file__).resolve().parent
KEYS = ("POSTGRES_PASSWORD", "PLATFORM_PASSWORD", "SEATS_PASSWORD", "ROOMS_PASSWORD",
        "MAINTENANCE_PASSWORD", "BOOTSTRAP_ADMIN_PASSWORD", "M1_SERVICE_KEY", "M2_SERVICE_KEY",
        "M3_SERVICE_KEY", "M2_OCCUPANCY_KEY", "M3_OCCUPANCY_KEY", "M1_CSRF_SECRET", "M1_CHECKIN_SECRET")


def initialize(path):
    try:
        fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    except FileExistsError:
        raise SystemExit("Existing .env preserved. Use the original credentials for this database.")
    with os.fdopen(fd, 'w', encoding='ascii', newline='\n') as out:
        for key in KEYS:
            value = (base64.b64encode(secrets.token_bytes(32)).decode()
                     if key.endswith('_SECRET') else secrets.token_urlsafe(32))
            out.write(f'{key}={value}\n')


if __name__ == '__main__':
    initialize(ROOT / '.env')
    print("Created infra/stack/.env for a new instance. Keep this file private.")
