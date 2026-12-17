import unittest

from pilot_release_guard import APP_ID, REPO, check_apk, check_previous, expected_version


class PilotReleaseGuardTest(unittest.TestCase):
    def setUp(self):
        self.env = dict(GITHUB_REPOSITORY=REPO, GITHUB_EVENT_NAME="push",
                        GITHUB_REF="refs/heads/test/ts-0.3.46")

    def test_only_exact_pilot_push(self):
        self.assertEqual(expected_version(self.env), "0.3.46")
        for field, value in (("GITHUB_REF", "refs/heads/main"),
                             ("GITHUB_REF", "refs/heads/test/ts-0.1.3"),
                             ("GITHUB_EVENT_NAME", "workflow_dispatch"),
                             ("GITHUB_REPOSITORY", "another/repo")):
            with self.subTest(field=field, value=value), self.assertRaises(RuntimeError):
                expected_version(dict(self.env, **{field: value}))

    def test_reject_wrong_apk(self):
        check_apk("0.3.46", APP_ID, "0.3.46", 1076, 24, False)
        for args in (("wrong.debug", "0.3.46", 1076, 24, True),
                     (APP_ID, "0.1.3", 1076, 24, False),
                     (APP_ID, "0.3.46", 1075, 24, False),
                     (APP_ID, "0.3.46", 1076, 26, False),
                     (APP_ID, "0.3.46", 1076, 24, True)):
            with self.subTest(args=args), self.assertRaises(RuntimeError):
                check_apk("0.3.46", *args)

    def test_reject_rollback_or_signer_change(self):
        old = dict(applicationId=APP_ID, certificateSha256="signer", versionName="0.3.45", versionCode=1075)
        new = dict(old, versionName="0.3.46", versionCode=1076)
        check_previous(old, new)
        for changed in (dict(old, versionName="0.3.46"), dict(old, versionCode=1076),
                        dict(old, certificateSha256="different"), dict(old, applicationId="wrong")):
            with self.subTest(changed=changed), self.assertRaises(RuntimeError):
                check_previous(changed, new)
