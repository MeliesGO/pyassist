"""随机数节点。"""
import random

def run(inputs, config, ctx):
    op = config.get("op", "int")
    min_val = int(inputs.get("min", config.get("min", 0)))
    max_val = int(inputs.get("max", config.get("max", 100)))

    if op == "int":
        result = random.randint(min_val, max_val)
    elif op == "float":
        result = random.uniform(min_val, max_val)
    elif op == "choice":
        choices = inputs.get("choices", config.get("choices", []))
        if isinstance(choices, str):
            choices = [x.strip() for x in choices.split(",")]
        result = random.choice(choices) if choices else None
    elif op == "bool":
        result = random.random() < 0.5
    elif op == "uuid":
        import uuid
        result = str(uuid.uuid4())
    else:
        result = random.randint(min_val, max_val)

    return {"result": result}
