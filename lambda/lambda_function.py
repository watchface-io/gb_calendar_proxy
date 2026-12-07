"""Calendar - GB: your own proxy as an AWS Lambda function with a Function URL (HTTPS included).

The work is done by ../python/proxy.py: deploy.sh puts that script and holidays.json in the same zip.
Settings: the environment variable PROXY_SECRET of the function (see README.md).
"""
import proxy


def lambda_handler(event, context):
    """One request of a Function URL (or an API Gateway HTTP API) -> its answer."""
    status, body = proxy.answer(event.get("queryStringParameters") or {})
    return {
        "statusCode": status,
        "headers": {"Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store"},
        "body": body.decode("utf-8"),
    }
