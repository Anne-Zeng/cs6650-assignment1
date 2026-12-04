#!/usr/bin/env python3
"""Apply a shared broker Ready limit without redeclaring/deleting existing queues.
Quiesce producers and drain first. Run on the broker host, or against local Docker.
"""
import argparse
import json
import subprocess

NAME = 'skitrak-admission'
PATTERN = r'^resort\.(10|[1-9])$'
PRIORITY = 50


def apply(run, limit, vhost):
    desired = {'max-length': limit, 'overflow': 'reject-publish'}
    policies = json.loads(run(['list_policies', '-p', vhost, '--formatter=json']))
    for policy in policies:
        definition = policy.get('definition', {})
        if isinstance(definition, str): definition = json.loads(definition)
        if (policy.get('name') == NAME and policy.get('pattern') == PATTERN
                and policy.get('apply-to') == 'queues' and policy.get('priority') == PRIORITY
                and definition == desired):
            return False  # Already installed: safe on broker restart with a nonempty queue.
    queues = json.loads(run(['list_queues', '-p', vhost, 'name', 'messages_ready',
                             'messages_unacknowledged', '--formatter=json']))
    raw = {'resort.' + str(i) for i in range(1, 11)}
    if any(q['name'] in raw and (q.get('messages_ready', 0) or q.get('messages_unacknowledged', 0)) for q in queues):
        raise RuntimeError('Refusing to lower capacity on nonempty raw queues. Stop producers and drain first; no data was deleted.')
    run(['set_policy', '-p', vhost, NAME, PATTERN, json.dumps(desired), '--apply-to', 'queues', '--priority', str(PRIORITY)])
    return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--container', default='skitrak-a2-rabbitmq-1')
    parser.add_argument('--vhost', default='/')
    parser.add_argument('--per-resort-limit', type=int, default=64)
    args = parser.parse_args()
    if not 1 <= args.per_resort_limit <= 99:
        parser.error('For ten queues, use 1..99 so the aggregate Ready cap remains below 1000')
    def run(arguments):
        return subprocess.check_output(['docker', 'exec', args.container, 'rabbitmqctl', '-q'] + arguments, text=True)
    changed = apply(run, args.per_resort_limit, args.vhost)
    print(('Installed' if changed else 'Verified') + f' shared reject-publish policy: {args.per_resort_limit} Ready messages per resort')


if __name__ == '__main__': main()
