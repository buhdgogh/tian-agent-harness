"""Explicitly configured OSS storage for knowledge-base originals."""

from urllib.parse import urlsplit


class OSSStorage:
    def __init__(self, settings):
        import oss2

        endpoint = settings.oss_endpoint or ""
        if "://" not in endpoint:
            endpoint = "https://" + endpoint
        parts = urlsplit(endpoint)
        if (parts.scheme != "https" or not parts.hostname or parts.username or parts.password or parts.query
                or parts.fragment or parts.path not in {"", "/"}):
            raise ValueError("OSS 必须使用有效的 HTTPS endpoint")
        if not settings.oss_bucket or not settings.oss_access_key_id or not settings.oss_access_key_secret:
            raise ValueError("OSS 原文存储缺少 bucket 或访问凭据")
        self.name = settings.oss_bucket
        self.bucket = oss2.Bucket(
            oss2.Auth(settings.oss_access_key_id.get_secret_value(), settings.oss_access_key_secret.get_secret_value()),
            endpoint, self.name, connect_timeout=10,
        )

    def put(self, space, document, content):
        key = f"knowledge-base/{space}/{document}"
        self.bucket.put_object(key, content)
        if not self.bucket.object_exists(key):
            raise OSError("OSS 上传后未找到对象")
        return f"oss://{self.name}/{key}"

    def delete(self, space, document):
        self.bucket.delete_object(f"knowledge-base/{space}/{document}")
