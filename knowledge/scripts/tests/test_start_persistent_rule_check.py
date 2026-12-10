"""start-persistent-rule-check.ps1 的契约单测：核对 Pilot-S3a 持久化规章卷与 ONLINE 配额透传边界。"""
import re
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "start-persistent-rule-check.ps1"


class StartPersistentRuleCheckContractTests(unittest.TestCase):
    def setUp(self):
        self.text = SCRIPT.read_text(encoding="utf-8")

    def test_online_allowance_relaxed_to_5000_and_quota_env_vars_forwarded(self):
        self.assertNotIn("1至24", self.text)
        self.assertNotRegex(self.text, r"-gt\s+24\b")
        self.assertIn("$allowance -lt 1 -or $allowance -gt 5000", self.text)

        for var in (
                "DASHSCOPE_API_KEY",
                "ZHKU_RULE_AGENT_AUTHORIZATION_ID",
                "ZHKU_RULE_AGENT_CALL_ALLOWANCE",
                "ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS",
                "ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS",
                "ZHKU_RULE_AGENT_ACTOR_WINDOW_SECONDS",
        ):
            self.assertIn(var, self.text)

    def test_rule_db_defaults_to_persistent_volume_with_ephemeral_fallback(self):
        self.assertIn("[switch]$EphemeralRuleDb", self.text)
        self.assertIn("$ruleVolumeName = 'zhkuagent-rulecheck-rules-data'", self.text)
        self.assertIn("$ruleContainerName = 'zhkuagent-rulecheck-rules'", self.text)
        self.assertNotRegex(self.text, r"docker\s+volume\s+rm|volume.*rm")
        self.assertNotIn("Invoke-Docker @('volume', 'rm'", self.text)
        self.assertIn("'--mount', ('type=volume,source=' + $ruleVolumeName + ',target=/var/lib/postgresql/data')", self.text)
        self.assertIn("'--tmpfs', '/var/lib/postgresql/data'", self.text)
        self.assertIn("if ($script:ruleEphemeral -and $script:ruleContainer -and -not $script:startSucceeded)", self.text)
        self.assertIn("$stopRuleResult = Invoke-Docker @('stop', $ruleTarget) 90", self.text)
        self.assertIn("$ruleDbPassword = if ([bool]$state['ruleEphemeral']) { [string]$state['rulePassword'] } elseif ($state['ruleDbPassword'])", self.text)

    def test_forbids_shared_demo_port_54329(self):
        self.assertRegex(self.text, re.escape("54329"))


if __name__ == "__main__":
    unittest.main()
