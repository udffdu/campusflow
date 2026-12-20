-- Explicitly selected by an account administrator. Never promote existing users.
INSERT INTO roles(code, name) VALUES ('SEAT_OPERATIONS', '运营管理员');
INSERT INTO role_permissions(role_code, permission)
VALUES ('SEAT_OPERATIONS', 'seats.operations.read');
