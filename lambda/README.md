# AWS Lambda

The Python proxy as a Lambda function with a Function URL. That address is https with a real certificate, so there
is nothing else to set up, and one calendar stays far within AWS's free tier.

You need an AWS account and the [aws CLI](https://aws.amazon.com/cli/), signed in with rights for Lambda and IAM.

```
./deploy.sh my-secret
```

It makes the function `calendar-gb-proxy` (with a role that may only write its own log) and prints the address to
put in the app: Settings > Own proxy address. Run it again after a change to upload the new code.

Leave out the secret and anyone who finds the address can use your proxy. To change it later: AWS console > Lambda >
the function > Configuration > Environment variables > `PROXY_SECRET`. Put `AWS_REGION=eu-west-1` in front for a
region near you (the default is `us-east-1`), or `FUNCTION_NAME=...` for another name.

No script? In the AWS console, create a Python function, upload the `lambda-upload` zip from the
[releases](https://github.com/Watchface-io/gb_calendar_proxy/releases), set the timeout to 20 seconds and add a Function URL with auth type NONE.

To remove it, delete the function and the role `calendar-gb-proxy-role`.
