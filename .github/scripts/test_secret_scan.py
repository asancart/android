"""Tests for secret_scan.py. Run: python3 -m unittest discover -s .github/scripts -p 'test_*.py'"""
import contextlib
import hashlib
import io
import unittest
from unittest import mock

import secret_scan as sc

# Put together from parts, so no line here is a finding itself.
BODY = "Ab3" * 14 + "x"
FAKE = {
    "platform secret": "token: ac_" + "live_" + BODY,
    "private key": "-----BEGIN RSA PRIVATE" + " KEY-----",
    "age key": "AGE-SECRET-" + "KEY-1" + "Q2" * 27,
    "AWS key": "id AKIA" + "ABCDEFGH23456789",
    "GitHub token": "ghp" + "_" + "a1" * 18,
    "JWT": "Bearer ey" + "J" + "a1" * 10 + ".ey" + "J" + "b2" * 10 + "." + "c3" * 12,
}
VALUE = "f3" * 24
THOUGHT_OF = ("Sommer" + "2026!", "S0mm" + "er!x", "pass" + "word20262027", "Tr0ub4" + "dor+3")


class Lines(unittest.TestCase):
    def test_each_kind_is_found(self):
        for kind, line in FAKE.items():
            self.assertIn(kind, [k for k, _ in sc.scan_line(line, set())], line)

    def test_assigned_secrets(self):
        for line in (f"POSTGRES_PASSWORD={VALUE}", f'  "client_secret": "{VALUE}",', f"S3_SECRET_KEY: {VALUE}  # local",
                     f'String apiKey = "{VALUE}";', f"ASANCART_CALLBACK_SECRET_KEYS=k1:{VALUE}=", f'login(password="{VALUE}")'):
            self.assertEqual([k for k, _ in sc.scan_line(line, set())], ["assigned secret"], line)

    def test_a_secret_in_the_middle_of_a_line(self):
        for line in (f"  -e POSTGRES_PASSWORD={VALUE} \\", f"export X_PASSWORD={VALUE} FOO=1", f'{{"password":"{VALUE}","user":"x"}}',
                     f"--spi-asancart-sms--kavenegar--api-key={VALUE} \\", f'password = "{VALUE}" + x', f"curl 'https://x.org/?token={VALUE}&a=1'"):
            self.assertEqual([k for k, _ in sc.scan_line(line, set())], ["assigned secret"], line)
        for kind, line in (("Kavenegar key", f"curl https://api.kavenegar.com/v1/{VALUE}/verify/lookup.json"), ("Kavenegar key", f"https://api.kavenegar.com/v1/{VALUE}"),
                           ("password in a URL", f"jdbc:postgresql://u:{VALUE}@h/db"), ("password in a URL", f"https://:{VALUE}@h")):
            self.assertEqual([k for k, _ in sc.scan_line(line, set())], [kind], line)

    def test_a_value_in_backticks_after_an_option_or_in_a_header(self):
        for line in (f"const apiKey = `{VALUE}`", f"`DB_PASSWORD`: `{VALUE}`", f"psql --password {VALUE} -h db", f"x --client-secret '{VALUE}' y",
                     f"curl -H 'x-api-key: {VALUE}' https://x.org", f"X-API-Key: {VALUE} and more text"):
            self.assertEqual([k for k, _ in sc.scan_line(line, set())], ["assigned secret"], line)

    def test_a_password_somebody_thought_of(self):
        for value in THOUGHT_OF:
            for line in (f"password={value}", f"DB_PASSWORD: {value} # for now", f'{{"password": "{value}", "user": "x"}}', f"const password = `{value}`;",
                         f"The password is `{value}` until Friday", f"psql --password {value} -h db", f"admin.py --db-password '{value}' add", f"x-api-key: {value} and more"):
                self.assertEqual([k for k, _ in sc.scan_line(line, set())], ["password"], line)
            for line in (f"postgres://app:{value}@db:5432/x", f"see `https://admin:{value}@ops.example.org/` for it"):
                self.assertEqual([k for k, _ in sc.scan_line(line, set())], ["password in a URL"], line)

    def test_what_is_no_password(self):
        for line in ("password: config.dbPassword2", "The password: `infra/keycloak/tests/otp_e2e.py`", "--password-file /run/secrets/db2", "psql --password -h db2.Example",
                     "--password $DB_PASSWORD_2", "password=${DB_PASSWORD_2:-}", "postgres://app:${DB_PASSWORD_2}@db/x", "postgres://user:password@host/db", "password: changeme",
                     "apiKey: string | undefined; // T3.169", "passwordEncoder = new Argon2PasswordEncoder(16)", "https://x.org:8443/a@b", "--key 12345678901234"):
            self.assertEqual(sc.scan_line(line, set()), [], line)

    def test_what_is_no_secret(self):
        for line in ("POSTGRES_PASSWORD=${POSTGRES_PASSWORD:?run ./setup.sh first}", "password=$(openssl rand -hex 24)",
                     "S3_SECRET_KEY=$(grep ^S3_SECRET_KEY= .env)", "secret: ENC[AES256_GCM,data:Zm9v,iv:YmFy]",
                     "String token = credentials.regenerateToken(account)", "private-key: /run/asancart-backup-key/walg",
                     "BACKEND_DB_PASSWORD: ci-throwaway-owner", "https://api.kavenegar.com/v1/{API-KEY}/verify/lookup.json",
                     "postgresql://u:${POSTGRES_PASSWORD_2026_LOCAL}@h/db", "String token = tokenOfTheYear2026Session.value()", 'throw new Bad("-----BEGIN PRIVATE KEY----- is missing")'):
            self.assertEqual(sc.scan_line(line, set()), [], line)

    def test_a_value_on_the_list_is_let_through(self):
        ok = sc.allowed(f"# why\n{hashlib.sha256(VALUE.encode()).hexdigest()}  made up for this test\n")
        self.assertEqual(sc.scan_line(f"token={VALUE}", ok), [])
        self.assertEqual(len(sc.scan_line(f"token={VALUE}0", ok)), 1)

    def test_the_list_wants_a_reason(self):
        for text in ("0" * 64, "secret  reason"):
            with self.assertRaises(ValueError):
                sc.allowed(text)

    def test_file_names(self):
        for name in (".env", "infra/local/.env", "certs/ca.key", "x/release.keystore", "walg-private.asc", "id_ed25519"):
            self.assertTrue(sc.scan_name(name, set()), name)
        for name in (".env.example", "apps/pay/.env.production", "walg-public.asc", "docs/key.md", "Keyboard.java"):
            self.assertFalse(sc.scan_name(name, set()), name)


# What `git show -U0` prints for a commit that adds a line to one file, a new .env and a line that looks
# like a header, and takes a secret out of another file.
DIFF = f"""diff --git a/conf/x.txt b/conf/x.txt
index 1..2 100644
--- a/conf/x.txt
+++ b/conf/x.txt
@@ -2,0 +3,2 @@ context token={VALUE}
+plain
+password={VALUE}
@@ -9 +11,3 @@
-old
+++ b/other
+-- x
+secret: {VALUE}
diff --git a/infra/.env b/infra/.env
new file mode 100644
--- /dev/null
+++ b/infra/.env
@@ -0,0 +1 @@
+A=1
diff --git a/gone.txt b/gone.txt
deleted file mode 100644
--- a/gone.txt
+++ /dev/null
@@ -1 +0,0 @@
-password={VALUE}
"""


class Commits(unittest.TestCase):
    """The scanner on recorded git output: no repository is made and no commit written."""

    def scan(self, diff, message="A change\n", commits="1111111111aa\n"):
        answers = {"rev-parse": ".", "rev-list": commits}
        fake = lambda *a: next((v for k, v in answers.items() if a[0] == k), message if "-s" in a else diff)
        out = io.StringIO()
        with mock.patch.object(sc, "git", fake), contextlib.redirect_stdout(out):
            return sc.main(["--range", "a..b"]), out.getvalue()

    def test_a_clean_commit_passes(self):
        code, out = self.scan("diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -0,0 +1 @@\n+one\n")
        self.assertEqual((code, out), (0, "secret scan passed: 1 commit(s), no secret\n"))
        self.assertEqual(self.scan("", commits="")[0], 0)

    def test_what_a_commit_adds_fails_with_its_place_and_never_the_value(self):
        code, out = self.scan(DIFF)
        self.assertEqual(code, 1)
        self.assertEqual([line.split(" (sha256")[0] for line in out.splitlines()[:-1]],
                         ["SECRET 1111111111 conf/x.txt:4: assigned secret", "SECRET 1111111111 conf/x.txt:13: assigned secret",
                          "SECRET 1111111111 infra/.env: file for secrets"])
        self.assertNotIn(VALUE, out)

    def test_every_commit_of_the_range_counts(self):
        # a later commit that takes the secret out again doesn't help: the first still has it
        self.assertEqual(self.scan(DIFF, commits="1111111111aa\n2222222222bb\n")[1].count("SECRET 2222222222"), 3)

    def test_the_message_counts(self):
        code, out = self.scan("", message=f"Use it\n\ntoken={VALUE}\n")
        self.assertEqual(code, 1)
        self.assertIn("SECRET 1111111111 its message: assigned secret", out)

    def test_a_range_git_does_not_know(self):
        with contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(sc.main(["--range", "nowhere-at-all..HEAD"]), 2)
        self.assertIn("can't run", err.getvalue())


if __name__ == "__main__":
    unittest.main()
