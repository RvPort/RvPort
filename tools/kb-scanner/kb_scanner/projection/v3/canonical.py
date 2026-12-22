"""单定义 JCS。整数仅接受跨语言无损范围，浮点使用最短往返表示。"""
import json
import math
from hashlib import sha256


def _number(value):
    if not math.isfinite(value):
        raise ValueError("non-finite number")
    if not value:
        return "0"
    if value < 0:
        return "-" + _number(-value)
    mantissa, _, exponent = repr(value).partition("e")
    if not exponent:
        return mantissa.removesuffix(".0")
    power = int(exponent)
    if power < -6 or power >= 21:
        return f"{mantissa}e{power:+d}"
    digits = mantissa.replace(".", "")
    if power < 0:
        return "0." + "0" * (-power - 1) + digits
    return (digits[:power + 1].ljust(power + 1, "0") + "." + digits[power + 1:]).rstrip(".")


def _encode(value):
    if isinstance(value, dict):
        keys = sorted(value, key=lambda k: k.encode("utf-16-be"))
        return "{" + ",".join(json.encoder.encode_basestring(k) + ":" + _encode(value[k]) for k in keys) + "}"
    if isinstance(value, (list, tuple)):
        return "[" + ",".join(map(_encode, value)) + "]"
    if isinstance(value, str):
        return json.encoder.encode_basestring(value)
    if isinstance(value, float):
        return _number(value)
    if type(value) is int:
        if abs(value) >= 2**53:
            raise ValueError("unsafe integer")
        return str(value)
    return json.dumps(value, allow_nan=False)


def canonical(value):
    return _encode(value).encode()


def reference(kind, data):
    if kind not in ("step", "edge"):
        raise ValueError("unknown definition kind")
    return kind[0] + ":" + sha256(kind.encode() + b"\0" + data).hexdigest()
