import unittest

from fix_e4_validation import validate


class E4GateTest(unittest.TestCase):
    def test_preset_anchor_with_zero_matches_blocks(self):
        task = {"meta": {"queryId": "q1", "query": "问法", "knownChunkId": "a",
                         "source": "2C", "candidateChunkIds": ["b"], "packIndex": 1}}
        output = {"parsed_json": {"taskId": "p1", "queryId": "q1",
                                  "grades": [{"chunkId": "b", "relevanceGrade": 2}]}}
        with self.assertRaisesRegex(ValueError, "0/0"):
            validate({"p1": task}, {"p1": output}, {"a": {}, "b": {}})
