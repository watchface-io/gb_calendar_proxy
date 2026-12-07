#!/usr/bin/env python3
"""The Lambda handler has no server to test, so this calls it the way a Function URL does."""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
os.environ["ICAL_TEST_FEED"] = os.path.join(HERE, "fixture.ics")
sys.path[:0] = [os.path.join(HERE, "..", "python"), os.path.join(HERE, "..", "lambda"), HERE]

import conformance  # noqa: E402
from lambda_function import lambda_handler  # noqa: E402


def fetch(query):
    reply = lambda_handler({"queryStringParameters": {k: str(v) for k, v in query.items()}}, None)
    return reply["statusCode"], reply["body"].encode("utf-8")


with open(os.path.join(HERE, "expected.json"), encoding="utf-8") as f:
    expected = json.load(f)
failed = 0
for name, query in conformance.CASES.items():
    got, problems = conformance.pages(fetch, query)
    ok = got == expected[name] and not problems
    print("%s  %s" % ("ok  " if ok else "FAIL", name))
    failed += not ok
if lambda_handler({}, None)["statusCode"] != 400:
    print("FAIL  no address")
    failed += 1
sys.exit(1 if failed else 0)
