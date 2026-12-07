# AWS Lambda

The Python proxy as a Lambda function with a Function URL. The address is `https://` with a real certificate, so
there is nothing else to set up, and a calendar for yourself stays far within AWS's free tier.

Needs an AWS account and the [aws CLI](https://aws.amazon.com/cli/), signed in with rights for Lambda and IAM.

```
./deploy.sh my-secret-word
```

The script makes the function `calendar-gb-proxy` (with a role that may only write its own log) and prints the
address to put in the app's setting **Own proxy address**. Run it again after a change to upload the new code.

| Setting | How |
|---|---|
| Region | `AWS_REGION=eu-west-1 ./deploy.sh ...` (default `us-east-1`). Pick one near you |
| Name of the function | `FUNCTION_NAME=my-name ./deploy.sh ...` |
| The secret | The first argument. Without it anyone who finds the address can use your proxy. To change it later: AWS console > Lambda > the function > Configuration > Environment variables > `PROXY_SECRET` |

Without the script, by hand in the AWS console: create a function with the Python runtime, upload a zip with
`lambda_function.py`, `../python/proxy.py` and `../holidays.json`, set the timeout to 20 seconds, and under
Configuration > Function URL create one with auth type NONE.

To remove it again: delete the function and the role `calendar-gb-proxy-role` in the AWS console.
