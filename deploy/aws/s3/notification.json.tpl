{
  "LambdaFunctionConfigurations": [
    {
      "Id": "originals-to-image-lambda",
      "LambdaFunctionArn": "${LAMBDA_ARN}",
      "Events": ["s3:ObjectCreated:*"],
      "Filter": {"Key": {"FilterRules": [{"Name": "prefix", "Value": "originals/"}]}}
    }
  ]
}
