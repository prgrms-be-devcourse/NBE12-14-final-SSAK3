# ============================================
# RE:ACT MySQL Backup Infrastructure
# Region: ap-northeast-2
# ============================================

# 1. S3 Backup Bucket
resource "aws_s3_bucket" "mysql_backup" {
  bucket_prefix = "${var.project_name}-mysql-backup-"
  force_destroy = false

  lifecycle {
    prevent_destroy = true
  }

  tags = {
    Name = "${var.project_name}-mysql-backup"
  }
}

# 2. Block Public Access
resource "aws_s3_bucket_public_access_block" "mysql_backup" {
  bucket = aws_s3_bucket.mysql_backup.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

# 3. Server-Side Encryption
resource "aws_s3_bucket_server_side_encryption_configuration" "mysql_backup" {
  bucket = aws_s3_bucket.mysql_backup.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# 4. Backup Retention
resource "aws_s3_bucket_lifecycle_configuration" "mysql_backup" {
  bucket = aws_s3_bucket.mysql_backup.id

  rule {
    id     = "mysql-backup-retention"
    status = "Enabled"

    filter {
      prefix = "mysql/"
    }

    expiration {
      days = 30
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}

# 5. IAM Policy for MySQL Backup
resource "aws_iam_role_policy" "mysql_backup" {
  name = "${var.project_name}-mysql-backup-policy"
  role = aws_iam_role.ec2_ssm.name

  policy = jsonencode({
    Version = "2012-10-17"

    Statement = [
      {
        Effect = "Allow"

        Action = [
          "s3:PutObject",
          "s3:GetObject",
          "s3:AbortMultipartUpload"
        ]

        Resource = "${aws_s3_bucket.mysql_backup.arn}/mysql/*"
      }
    ]
  })
}
