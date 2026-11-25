"""Terminate expired managed instances even when GameCloud is offline."""

import logging
import os
import time

import boto3


def handler(event, context):
    ec2 = boto3.client("ec2")
    deployment = os.environ["DEPLOYMENT"]
    now = int(time.time())
    max_age = int(os.environ["LEASE_MAX_MINUTES"]) * 60
    expired = []
    pages = ec2.get_paginator("describe_instances").paginate(Filters=[
        {"Name": "tag:ManagedBy", "Values": ["GameCloud"]},
        {"Name": "tag:GameCloudDeployment", "Values": [deployment]},
        {"Name": "instance-state-name", "Values": ["pending", "running", "stopping", "stopped"]},
    ])
    for page in pages:
        for reservation in page["Reservations"]:
            for instance in reservation["Instances"]:
                tags = {tag["Key"]: tag["Value"] for tag in instance.get("Tags", [])}
                age_limit = int(instance["LaunchTime"].timestamp()) + max_age
                try:
                    deadline = int(tags.get("GameCloudExpiresAt", ""))
                except ValueError:
                    logging.error("Missing lease tag on %s", instance["InstanceId"])
                    deadline = age_limit
                if min(deadline, age_limit) <= now:
                    expired.append(instance["InstanceId"])
    for instance_id in expired:
        ec2.terminate_instances(InstanceIds=[instance_id])
    return {"terminated": expired}
