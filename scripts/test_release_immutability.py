"""Offline negative controls for Galactifun release immutability.
This checks workflow policy, not historical-world/runtime certification.
"""
from pathlib import Path
import re
import unittest


ROOT = Path(__file__).resolve().parents[1]
PUSH = "  push:\n    branches: [master]\n"
CONDITION = "    if: >-\n      (github.event_name == 'workflow_dispatch' && inputs.publish == true && github.ref == 'refs/heads/master') ||\n      (github.event_name == 'push' && github.ref == 'refs/heads/master' &&\n       contains(github.event.head_commit.message, '[release-galactifun-1.0.11]'))"


class PolicyError(ValueError):
    pass


def verify_policy(build: str, release: str) -> None:
    """Fail closed if CI gains an automatic publisher or a mutable release path."""
    if not re.search(r"(?m)^permissions:\s*\n  contents: read\s*$", build):
        raise PolicyError("Normal build must use read-only repository permissions")
    if "actions/upload-artifact@v7" not in build:
        raise PolicyError("Normal build must retain its canonical raw JAR artifact")
    if "gh release " in build or "gh api repos/" in build:
        raise PolicyError("Normal build must never publish or mutate releases")
    if release.count(PUSH) != 1 or len(re.findall(r"(?m)^  push:", release)) != 1:
        raise PolicyError("Only the exact master push trigger is allowed")
    if re.search(r"(?m)^  (?:pull_request|schedule|workflow_run):", release):
        raise PolicyError("Unexpected release workflow event")
    if "  workflow_dispatch:" not in release:
        raise PolicyError("Release workflow needs explicit manual dispatch")
    if "type: boolean" not in release or "default: false" not in release:
        raise PolicyError("Release must require an explicit disabled-by-default publish input")
    if release.count(CONDITION) != 1:
        raise PolicyError("Release job must require manual confirmation or exact version marker")
    for guard in (
        'test "$(git rev-parse HEAD)" = "$GITHUB_SHA"',
        "test \"$VERSION\" = '1.0.11'",
        "git log -1 --format=%B | grep -Fq '[release-galactifun-1.0.11]'",
        "elif ! grep -Fq 'HTTP 404'",
        'gh api --method POST "repos/$GITHUB_REPOSITORY/git/refs" -f "ref=refs/tags/$TAG" -f "sha=$GITHUB_SHA"',
        'gh release create "$TAG" "$JAR" --verify-tag',
        'cmp "$JAR" "verified-release/$OUTPUT_NAME"',
    ):
        if guard not in release:
            raise PolicyError("Missing marker guard: " + guard)
    if release.count('test "$(gh api "repos/$GITHUB_REPOSITORY/git/ref/heads/master" --jq \'.object.sha\')" = "$GITHUB_SHA"') != 2:
        raise PolicyError("Exact current master must be verified twice")
    if "--clobber" in release or "gh release delete-asset" in release or "gh release upload" in release:
        raise PolicyError("An existing release asset may never be rewritten")
    if "REQUESTED_TAG: ${{ inputs.tag }}" not in release:
        raise PolicyError("Requested tag must be passed as an environment value")
    if 'if [[ "$REQUESTED_TAG" != "$TAG" ]]' not in release:
        raise PolicyError("Release tag must match the exact JAR version")
    view = 'gh release view "$TAG"'
    create = 'gh release create "$TAG"'
    if view not in release or create not in release or release.index(view) > release.index(create):
        raise PolicyError("Existing-release existence guard must precede creation")
    if 'Refusing to modify the existing immutable release' not in release:
        raise PolicyError("Existing release must be rejected")
    if 'if [[ "$GITHUB_REF" != refs/heads/master ]]' not in release:
        raise PolicyError("Manual publication must run from default branch only")
    if 'git ls-remote --exit-code --refs origin "refs/tags/$TAG"' not in release:
        raise PolicyError("An existing immutable Git tag must be rejected")
    if 'if [[ "$tag_status" -ne 2 ]]' not in release:
        raise PolicyError("Tag lookup errors must fail closed")
    if 'Refusing to reuse existing immutable tag' not in release:
        raise PolicyError("Existing tag must cause an explicit refusal")

    # The two-pass verification must never erase a successfully built JAR.
    if 'sha256sum "$JAR" > .ci/release-jar.sha256' not in release:
        raise PolicyError("Preserve the exact release candidate digest before compatibility build")
    if 'sha256sum --check --strict .ci/release-jar.sha256' not in release:
        raise PolicyError("Recheck exact release JAR bytes before publishing")
    if 'unzip -t "build/libs/${OUTPUT_NAME}"' not in release:
        raise PolicyError("Preserved release JAR must remain a readable archive")
    if release.count('grep -F "version: \'$VERSION\'"') != 2:
        raise PolicyError("Both release artifact checks must use current version, not a stale tag")
    release_compat = release.split("      - name: Verify Paper 26.3 stable compilation against current Slimefun", 1)[-1].split(
        "      - name: Recheck preserved release artifact", 1
    )[0]
    if 'run: ./gradlew compileJava test --no-daemon' not in release_compat or \
            'run: ./gradlew clean compileJava test --no-daemon' in release_compat:
        raise PolicyError("Paper compatibility pass must never delete the release JAR")
    if "-PpaperVersion=26.3.build.205-stable -PtargetJvm=25" not in release_compat:
        raise PolicyError("Current Paper 26.3 stable compiler matrix must be tested")
    if "python3 scripts/verify_native_paper_restart.py" not in release or \
            '--plugin "build/libs/${OUTPUT_NAME}"' not in release:
        raise PolicyError("Release must test the exact saved JAR through native restart")
    if release.count("sha256sum --check --strict .ci/release-jar.sha256") != 2:
        raise PolicyError("Release JAR must remain byte-identical after restart")

    verify_native_candidate_gates(build, release)

    # Require both newer runtime pairings in the publisher, not just in PR CI.
    publish = release.index("      - name: Publish a new release only")
    qualification = release[:publish]
    for core in (".ci/Slimefun-Legacy4.1.83.jar", ".ci/core-candidate.jar"):
        if f'--core {core}' not in qualification:
            raise PolicyError("Missing native release pairing: " + core)
        if f'-PslimefunCoreJar={core}' not in qualification:
            raise PolicyError("Missing release compile pairing: " + core)
    if qualification.count('--plugin "build/libs/${OUTPUT_NAME}"') != 3:
        raise PolicyError("All three native lanes must exercise the exact release JAR")
    if "run: ./gradlew clean compileJava test" in qualification:
        raise PolicyError("Compatibility validation cannot delete the candidate JAR")
    if qualification.rindex("sha256sum --check --strict .ci/release-jar.sha256") < qualification.rindex("--core .ci/core-candidate.jar"):
        raise PolicyError("Final digest verification must follow the last native pairing")
    if 'ref: a015e3acdd792053652ec75d3ef7c9be33b24138' not in qualification:
        raise PolicyError("Release candidate core must be source-pinned")
    if 'echo "1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73  $CORE"' not in qualification:
        raise PolicyError("Official v83 release pairing must remain digest-pinned")


def verify_native_candidate_gates(build: str, release: str) -> None:
    """Every release rebuild must run the same native overflow and connected gates on its own JAR."""
    start = "      - name: Resolve exact Paper 273 overflow probe API\n"
    build_end = "      - name: Upload canonical raw JAR artifact\n"
    release_end = "      - name: Recheck release JAR after native restart\n"
    def extract(workflow: str, end: str) -> str:
        if workflow.count(start) != 1 or workflow.count(end) != 1:
            raise PolicyError("Missing or duplicate candidate-native gate boundary")
        begin, finish = workflow.index(start), workflow.index(end)
        if begin >= finish:
            raise PolicyError("Candidate-native gate is not before final artifact validation")
        return workflow[begin:finish]
    candidate = extract(build, build_end)
    publisher = extract(release, release_end)
    normalized = (publisher.replace("build/libs/${OUTPUT_NAME}", "dist/${OUTPUT_NAME}")
                  .replace("name: release-paper-26.3-native-overflow-admission\n",
                           "name: paper-26.3-native-overflow-admission\n")
                  .replace("name: release-paper-26.3-native-overflow-abrupt\n",
                           "name: paper-26.3-native-overflow-abrupt\n")
                  .replace("name: release-paper-26.3-native-overflow-mid-transfer\n",
                           "name: paper-26.3-native-overflow-mid-transfer\n")
                  .replace("name: release-paper-26.3-connected-teleport\n",
                           "name: paper-26.3-connected-teleport\n")
                  .replace('-PprojectVersion="$VERSION"', "-PprojectVersion=1.0.11"))
    if candidate != normalized:
        raise PolicyError("Publisher and CI must run identical native candidate gates")
    required = (
        "--mid-transfer",
        "--work .ci/overflow-mid-transfer",
        "name: paper-26.3-native-overflow-mid-transfer\n",
        "--work .ci/overflow-abrupt",
        "name: paper-26.3-native-overflow-abrupt\n",
        "python3 scripts/test_rocket_overflow_receipts.py",
        "python3 -O scripts/test_rocket_overflow_receipts.py",
        "npm ci --ignore-scripts --no-audit --no-fund",
        "python3 scripts/run_native_teleport_permits.py",
        "--bridge-dir .ci/teleport-bridge",
        "f7ee2e4f5bc9fd3fa93f4f5ae7e8a2292eb8adf8a0fbdbffbf880833bb4d7259",
        "181f3aadbd172ddc1819e2114d0c2aeccc640f2f1adf6d92144bfbedf1a96e83",
    )
    for token in required:
        if candidate.count(token) != 1:
            raise PolicyError("Missing or duplicate native candidate requirement: " + token)
    for token in ("python3 scripts/run_native_rocket_overflow.py", "--mode fixed", "--require-clean-runtime",
                  "--paper .ci/overflow/paper-26.3-273.jar"):
        if candidate.count(token) != 3:
            raise PolicyError("All three recovery lanes must retain strict fixed-mode validation: " + token)
    if candidate.count("--abrupt-after-save") != 2:
        raise PolicyError("Both abrupt lanes must retain explicit pre-kill save qualification")
    abrupt_start = "      - name: Native abrupt process recovery after explicit world save\n"
    abrupt_end = "      - name: Retain abrupt native proof and failed state\n"
    if candidate.count(abrupt_start) != 1 or candidate.count(abrupt_end) != 1:
        raise PolicyError("Missing or duplicate abrupt recovery steps")
    abrupt = candidate.split(abrupt_start, 1)[1].split(abrupt_end, 1)[0]
    for token in ("python3 scripts/run_native_rocket_overflow.py", "--mode fixed",
                  "--work .ci/overflow-abrupt", "--require-clean-runtime --abrupt-after-save",
                  "--paper .ci/overflow/paper-26.3-273.jar", "--core .ci/Slimefun-Legacy4.1.83.jar"):
        if abrupt.count(token) != 1:
            raise PolicyError("Missing abrupt recovery requirement: " + token)
    mid_start = "      - name: Native abrupt process recovery during real in-flight transfer\n"
    mid_end = "      - name: Retain in-flight native proof and failed state\n"
    if candidate.count(mid_start) != 1 or candidate.count(mid_end) != 1:
        raise PolicyError("Missing or duplicate in-flight recovery steps")
    mid = candidate.split(mid_start, 1)[1].split(mid_end, 1)[0]
    for token in ("python3 scripts/run_native_rocket_overflow.py", "--mode fixed",
                  "--work .ci/overflow-mid-transfer", "--require-clean-runtime --abrupt-after-save --mid-transfer",
                  "--paper .ci/overflow/paper-26.3-273.jar", "--core .ci/Slimefun-Legacy4.1.83.jar"):
        if mid.count(token) != 1:
            raise PolicyError("Missing in-flight recovery requirement: " + token)
    for token in ('--addon "dist/${OUTPUT_NAME}"',
                  '--source-commit "$(git rev-parse HEAD)"',
                  '--source-tree "$(git rev-parse HEAD^{tree})"',
                  '--addon-sha256 "$(sha256sum "dist/${OUTPUT_NAME}" | cut -d\' \' -f1)"'):
        if candidate.count(token) != 4 or abrupt.count(token) != 1 or mid.count(token) != 1:
            raise PolicyError("All four native gates must bind the exact rebuilt artifact/source: " + token)
    if "continue-on-error:" in candidate:
        raise PolicyError("Candidate-native qualification cannot ignore failures")
    conditions = re.findall(r"(?m)^        if: (.+)$", candidate)
    if conditions != ["always()", "always()", "always()", "always()"]:
        raise PolicyError("Only the four evidence-retention steps may be conditional")
    if release.index(release_end) >= release.index("      - name: Publish a new release only"):
        raise PolicyError("Candidate-native verification must precede publication")


class ReleaseImmutabilityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.build = (ROOT / ".github/workflows/gradle.yml").read_text(encoding="utf-8")
        cls.release = (ROOT / ".github/workflows/release.yml").read_text(encoding="utf-8")

    def test_current_policy(self):
        verify_policy(self.build, self.release)

    def test_master_push_cannot_publish(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build + "\n      - run: gh release upload v1.0.7 x.jar\n", self.release)

    def test_normal_build_cannot_gain_write_permissions(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build.replace("contents: read", "contents: write"), self.release)

    def test_no_auto_release_tag_trigger(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace("on:\n", "on:\n  push:\n    tags: ['v*']\n", 1))

    def test_no_clobber_or_asset_delete(self):
        for command in ("gh release upload --clobber", "gh release delete-asset"):
            with self.subTest(command=command):
                with self.assertRaises(PolicyError):
                    verify_policy(self.build, self.release + "\n" + command)

    def test_publish_is_explicit_not_implicit(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(CONDITION, "    if: always()"))

    def test_marker_must_be_version_specific(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(CONDITION, CONDITION.replace("[release-galactifun-1.0.11]", "[release]")))

    def test_downloaded_bytes_must_match(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace('cmp "$JAR" "verified-release/$OUTPUT_NAME"', 'true'))

    def test_existing_release_is_a_terminal_blocker(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                'Refusing to modify the existing immutable release', 'Proceed with overwriting'))

    def test_tag_cannot_differ_from_artifact_version(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                'if [[ "$REQUESTED_TAG" != "$TAG" ]]', 'if [[ "$REQUESTED_TAG" == "" ]]'))

    def test_cannot_remove_publisher_existence_gate(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace('gh release view "$TAG"', 'true'))

    def test_cannot_publish_from_review_branch(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                'if [[ "$GITHUB_REF" != refs/heads/master ]]', 'if [[ "$GITHUB_REF" == any ]]'))

    def test_cannot_reuse_orphan_git_tag(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                'git ls-remote --exit-code --refs origin "refs/tags/$TAG"', 'true'))

    def test_tag_lookup_errors_must_fail_closed(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace('if [[ "$tag_status" -ne 2 ]]', 'if false'))

    def test_cannot_reintroduce_destructive_second_clean(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                "run: ./gradlew compileJava test --no-daemon",
                "run: ./gradlew clean compileJava test --no-daemon"))

    def test_digest_guard_cannot_be_removed(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                "sha256sum --check --strict .ci/release-jar.sha256", "true"))

    def test_reject_pinned_old_version_checks(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                'grep -F "version: \'$VERSION\'"', 'grep -F "version: \'1.0.7\'"'))

    def test_cannot_skip_native_paper_restart(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                "python3 scripts/verify_native_paper_restart.py", "true"))

    def test_cannot_build_against_old_26_3_alpha(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                "-PpaperVersion=26.3.build.205-stable -PtargetJvm=25",
                "-PpaperVersion=26.3-rc-3.build.1-alpha"))
    def test_cannot_replace_raw_jar_with_unverified_sources(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build.replace("actions/upload-artifact@v7", "actions/download-artifact@v7"), self.release)


    def test_cannot_omit_newer_native_pairings(self):
        for core in (".ci/Slimefun-Legacy4.1.83.jar", ".ci/core-candidate.jar"):
            with self.subTest(core=core), self.assertRaises(PolicyError):
                verify_policy(self.build, self.release.replace(f"--core {core}", "--core other.jar"))

    def test_cannot_replace_publisher_core_source_pin(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                "ref: a015e3acdd792053652ec75d3ef7c9be33b24138", "ref: master"))

    def test_cannot_remove_v83_digest_pin(self):
        with self.assertRaises(PolicyError):
            verify_policy(self.build, self.release.replace(
                "1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73", "0"))

    def test_native_candidate_gates_cannot_be_omitted_or_bypassed(self):
        for token in ("python3 scripts/run_native_rocket_overflow.py",
                      "python3 scripts/run_native_teleport_permits.py",
                      "python3 -O scripts/test_rocket_overflow_receipts.py",
                      "--require-clean-runtime", "--abrupt-after-save", "--paper .ci/overflow/paper-26.3-273.jar"):
            with self.subTest(token=token), self.assertRaises(PolicyError):
                verify_native_candidate_gates(self.build.replace(token, "true"),
                                              self.release.replace(token, "true"))

    def test_abrupt_gate_cannot_be_removed_from_both_workflows(self):
        start = "      - name: Native abrupt process recovery after explicit world save\n"
        end = "      - name: Set up pinned connected teleport client\n"
        def remove(workflow):
            return workflow[:workflow.index(start)] + workflow[workflow.index(end):]
        with self.assertRaises(PolicyError):
            verify_native_candidate_gates(remove(self.build), remove(self.release))

    def test_abrupt_gate_cannot_be_substituted_with_graceful_restart(self):
        token = "--require-clean-runtime --abrupt-after-save"
        with self.assertRaises(PolicyError):
            verify_native_candidate_gates(self.build.replace(token, "--require-clean-runtime"),
                                          self.release.replace(token, "--require-clean-runtime"))

    def test_mid_transfer_gate_cannot_be_substituted_with_post_save_kill(self):
        token = "--require-clean-runtime --abrupt-after-save --mid-transfer"
        with self.assertRaises(PolicyError):
            verify_native_candidate_gates(self.build.replace(token, "--require-clean-runtime --abrupt-after-save"),
                                          self.release.replace(token, "--require-clean-runtime --abrupt-after-save"))

    def test_publisher_native_gates_cannot_test_different_jar(self):
        with self.assertRaises(PolicyError):
            verify_native_candidate_gates(self.build, self.release.replace(
                '--addon "build/libs/${OUTPUT_NAME}"', '--addon "previous.jar"'))

    def test_native_candidate_gates_cannot_ignore_failure(self):
        token = "      - name: Native connected teleport permission and saved-marker restart\n"
        for inject in ("        continue-on-error: true\n", "        if: false\n"):
            with self.subTest(inject=inject), self.assertRaises(PolicyError):
                verify_native_candidate_gates(self.build.replace(token, token + inject),
                                              self.release.replace(token, token + inject))

    def test_native_candidate_gates_cannot_use_stale_source(self):
        token = '--source-commit "$(git rev-parse HEAD)"'
        with self.assertRaises(PolicyError):
            verify_native_candidate_gates(self.build.replace(token, "--source-commit old"),
                                          self.release.replace(token, "--source-commit old"))

if __name__ == "__main__":
    unittest.main()
