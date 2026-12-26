"""哈希计算节点。"""
import hashlib

def run(inputs, config, ctx):
    text = str(inputs.get("text", ""))
    algo = config.get("algo", "md5")

    data = text.encode("utf-8")
    if algo == "md5":
        result = hashlib.md5(data).hexdigest()
    elif algo == "sha1":
        result = hashlib.sha1(data).hexdigest()
    elif algo == "sha256":
        result = hashlib.sha256(data).hexdigest()
    elif algo == "sha512":
        result = hashlib.sha512(data).hexdigest()
    else:
        result = hashlib.md5(data).hexdigest()

    return {"hash": result, "algo": algo}
