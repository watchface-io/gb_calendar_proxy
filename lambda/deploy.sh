#!/bin/bash
# Puts the proxy on AWS Lambda with a public https address (a Function URL), or updates its code when it is
# there already.
#
#   ./deploy.sh [secret]
#
# secret: a word of your own. Requests then need ?t=<secret>: put it behind the address in the app.
#         Only used when the function is made; change it later in the AWS console (Configuration >
#         Environment variables > PROXY_SECRET).
#
# Needs the aws CLI, signed in with rights for Lambda and IAM. Region: AWS_REGION, default us-east-1.
# Name of the function: FUNCTION_NAME, default calendar-gb-proxy.
set -e

SECRET="${1:-}"
REGION="${AWS_REGION:-us-east-1}"
NAME="${FUNCTION_NAME:-calendar-gb-proxy}"
ROLE_NAME="$NAME-role"
HERE="$(cd "$(dirname "$0")" && pwd)"

# The zip: the handler, the proxy itself and the holiday tables
ZIP="$(mktemp -d)/proxy.zip"
zip -qj "$ZIP" "$HERE/lambda_function.py" "$HERE/../python/proxy.py" "$HERE/../holidays.json"

if aws lambda get-function --function-name "$NAME" --region "$REGION" > /dev/null 2>&1; then
    echo "Updating the code of $NAME ..."
    aws lambda update-function-code --function-name "$NAME" --region "$REGION" --zip-file "fileb://$ZIP" > /dev/null
    aws lambda wait function-updated-v2 --function-name "$NAME" --region "$REGION"
else
    # A role that may only write its own log
    if ! ROLE_ARN=$(aws iam get-role --role-name "$ROLE_NAME" --query Role.Arn --output text 2>/dev/null); then
        echo "Creating the role $ROLE_NAME ..."
        ROLE_ARN=$(aws iam create-role --role-name "$ROLE_NAME" --query Role.Arn --output text \
            --assume-role-policy-document '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}')
        aws iam attach-role-policy --role-name "$ROLE_NAME" \
            --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole
        echo "Waiting for the role to be usable ..."
        sleep 12
    fi
    echo "Creating the function $NAME ..."
    aws lambda create-function --region "$REGION" --function-name "$NAME" \
        --description "Calendar - GB proxy: Google Calendar to events for a Garmin watch" \
        --runtime python3.13 --architectures arm64 --role "$ROLE_ARN" \
        --handler lambda_function.lambda_handler --timeout 20 --memory-size 256 \
        --zip-file "fileb://$ZIP" --environment "Variables={PROXY_SECRET=$SECRET}" > /dev/null
    aws lambda wait function-active-v2 --function-name "$NAME" --region "$REGION"
    # The public https address. Anyone may call it: the calendar address in the request is the key, and your secret
    aws lambda create-function-url-config --function-name "$NAME" --auth-type NONE --region "$REGION" > /dev/null
    aws lambda add-permission --function-name "$NAME" --statement-id FunctionURLAllowPublicAccess \
        --action lambda:InvokeFunctionUrl --principal "*" --function-url-auth-type NONE --region "$REGION" > /dev/null
    # Also needed for new Function URLs since October 2025 (an older aws CLI does not know the flag: then it is not needed)
    aws lambda add-permission --function-name "$NAME" --statement-id FunctionURLInvokeAllowPublicAccess \
        --action lambda:InvokeFunction --principal "*" --invoked-via-function-url --region "$REGION" > /dev/null 2>&1 || true
fi

URL=$(aws lambda get-function-url-config --function-name "$NAME" --region "$REGION" --query FunctionUrl --output text)
echo
echo "Done. Put this in the app's setting \"Own proxy address\":"
if [ -n "$SECRET" ]; then echo "  $URL?t=$SECRET"; else echo "  $URL"; fi
echo "Opened in a browser it answers {\"err\":400} (or 403 with a secret): then it works."
