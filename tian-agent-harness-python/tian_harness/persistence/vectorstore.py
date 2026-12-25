"""Optional Milvus adapter for the Java collection and partition layout."""

import json


class MilvusStore:
    def __init__(self, settings):
        from pymilvus import MilvusClient

        self.client = MilvusClient(uri=settings.milvus_uri, db_name=settings.milvus_database,
                                   token=settings.milvus_token.get_secret_value() if settings.milvus_token else "")
        self.collection = settings.milvus_collection
        self.dimensions = settings.embedding_dimensions

    def location(self, space, binding):
        name = self.collection if binding is None else f"{self.collection}_embedding_{binding['dimensions']}"
        return name, "_default" if space == "medical" else "space_" + space

    def ensure(self, name, partition, dimensions):
        if not self.client.has_collection(name):
            from pymilvus import DataType

            schema = self.client.create_schema(auto_id=False, enable_dynamic_field=False)
            for field, length in (("node_id", 200), ("doc_id", 128), ("parent_id", 200), ("title", 512),
                                  ("source_uri", 4096), ("content_sha256", 128), ("chunk_text", 32000),
                                  ("metadata_json", 16000)):
                schema.add_field(field, datatype=DataType.VARCHAR, max_length=length, is_primary=field == "node_id")
            schema.add_field("level_no", datatype=DataType.INT32)
            schema.add_field("ordinal_no", datatype=DataType.INT32)
            schema.add_field("embedding", datatype=DataType.FLOAT_VECTOR, dim=dimensions)
            index = self.client.prepare_index_params()
            index.add_index(field_name="embedding", index_type="AUTOINDEX", metric_type="COSINE")
            self.client.create_collection(name, schema=schema, index_params=index)
        if partition != "_default" and not self.client.has_partition(name, partition):
            self.client.create_partition(name, partition)

    def upsert(self, space, binding, rows, vectors):
        if not vectors:
            return
        name, partition = self.location(space, binding)
        self.ensure(name, partition, len(vectors[0]))
        items = []
        for row, vector in zip((row for row in rows if row[4]), vectors, strict=True):
            items.append(dict(node_id=row[0], doc_id=row[1], parent_id=row[2] or "", level_no=row[3],
                              ordinal_no=row[5], title=row[6], source_uri=row[7], content_sha256=row[8],
                              chunk_text=row[9], metadata_json=row[10], embedding=vector))
        for offset in range(0, len(items), 128):
            self.client.upsert(name, items[offset:offset+128], partition_name=partition)

    def search(self, space, binding, vector, limit):
        name, partition = self.location(space, binding)
        if not self.client.has_collection(name) or not self.client.has_partition(name, partition):
            return {}
        self.client.load_partitions(name, [partition])
        rows = self.client.search(name, [vector], anns_field="embedding", limit=limit,
                                  partition_names=[partition], search_params={"metric_type":"COSINE"})
        return {str(row["id"]): float(row["distance"]) for row in rows[0]} if rows else {}

    def delete(self, space, binding, doc_id):
        name, partition = self.location(space, binding)
        if not self.client.has_collection(name) or not self.client.has_partition(name, partition):
            return
        if doc_id is not None:
            self.client.delete(name, filter="doc_id == " + json.dumps(doc_id), partition_name=partition)
        elif partition != "_default":
            self.client.release_partitions(name, [partition])
            self.client.drop_partition(name, partition)
