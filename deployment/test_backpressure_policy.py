import importlib.util
import json
from pathlib import Path
import unittest

spec=importlib.util.spec_from_file_location('admission_policy',Path(__file__).with_name('apply-backpressure-policy.py'))
policy=importlib.util.module_from_spec(spec);spec.loader.exec_module(policy)


class PolicyTest(unittest.TestCase):
    def test_existing_busy_queue_is_never_truncated_by_migration(self):
        calls=[]
        def run(args):
            calls.append(args)
            return json.dumps([] if 'list_policies' in args else [{'name':'resort.1','messages_ready':1,'messages_unacknowledged':0}])
        with self.assertRaises(RuntimeError):policy.apply(run,64,'/')
        self.assertFalse(any('set_policy' in args for args in calls))

    def test_empty_broker_gets_reject_policy_only_for_raw_queues(self):
        calls=[]
        def run(args):calls.append(args);return '[]'
        self.assertTrue(policy.apply(run,64,'/'))
        command=calls[-1]
        self.assertIn('set_policy',command)
        self.assertIn(r'^resort\.(10|[1-9])$',command)
        definition=next(json.loads(a) for a in command if a.startswith('{'))
        self.assertEqual({'max-length':64,'overflow':'reject-publish'},definition)

    def test_existing_matching_policy_does_not_touch_backlog(self):
        calls=[]
        def run(args):
            calls.append(args)
            return json.dumps([{'name':policy.NAME,'pattern':policy.PATTERN,'apply-to':'queues','priority':50,'definition':{'max-length':64,'overflow':'reject-publish'}}])
        self.assertFalse(policy.apply(run,64,'/'))
        self.assertEqual(1,len(calls))

    def test_same_named_exchange_policy_does_not_protect_raw_queues(self):
        wrong = {'name': policy.NAME, 'pattern': policy.PATTERN, 'apply-to': 'exchanges',
                 'priority': 50, 'definition': {'max-length': 64, 'overflow': 'reject-publish'}}
        calls = []
        def run(args):
            calls.append(args)
            return json.dumps([wrong] if 'list_policies' in args else [])
        self.assertTrue(policy.apply(run, 64, '/'))
        self.assertIn('set_policy', calls[-1])


if __name__=='__main__':unittest.main()
