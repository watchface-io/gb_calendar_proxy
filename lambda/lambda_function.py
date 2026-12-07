# The Python proxy as an AWS Lambda function behind a Function URL.
# deploy.sh zips this file together with ../python/proxy.py and ../holidays.json.
import proxy


def lambda_handler(event, context):
    status, body = proxy.answer(event.get("queryStringParameters") or {})
    return {
        "statusCode": status,
        "headers": {"Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store"},
        "body": body.decode("utf-8"),
    }
