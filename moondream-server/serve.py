#!/usr/bin/env python3
"""Local Moondream inference server for GroqBot's find_and_tap/read_screen tools.

Runs the 0.5B ONNX model on-device (Termux) and speaks the same HTTP contract
as Moondream's cloud API (POST /caption, /query, /detect, /point with an
`image_url` data-URI body) so MoondreamClient.kt can hit either one by just
changing the base URL — no cloud API key, no network round-trip.

The 0.5B weights don't ship a 'point' template (only caption/query/detect), so
/point is emulated here: run detect() and return the center of the first
matching box, in the same {"points": [{"x":.., "y":..}]} shape the cloud API
returns.
"""
import argparse
import json
import urllib.parse
from http import server

from moondream.onnx_vl import OnnxVL
from moondream.server import MoondreamHandler


class LocalHandler(MoondreamHandler):
    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/point" and "point" not in self.model.templates:
            self._point_via_detect()
            return
        super().do_POST()

    def _point_via_detect(self) -> None:
        try:
            if self.headers.get("Content-Type") != "application/json":
                raise ValueError("Content-Type must be application/json")
            content_length = int(self.headers.get("Content-Length", 0))
            if content_length == 0:
                raise ValueError("No data received")
            payload = json.loads(self.rfile.read(content_length))
            image_url = payload.get("image_url")
            object_name = payload.get("object")
            if not image_url or not object_name:
                raise ValueError("image_url and object are required")
            image = self.decode_base64_image(image_url)
            result = self.model.detect(image, object_name)
            objects = result.get("objects", [])
            if not objects:
                self.send_json_response({"points": []})
                return
            box = objects[0]
            cx = (box["x_min"] + box["x_max"]) / 2
            cy = (box["y_min"] + box["y_max"]) / 2
            self.send_json_response({"points": [{"x": cx, "y": cy}]})
        except Exception as e:
            self.send_error_response(str(e))


def main() -> None:
    parser = argparse.ArgumentParser(description="Local Moondream server for GroqBot")
    parser.add_argument("--model", required=True, help="Path to a .mf model file")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=3475)
    args = parser.parse_args()

    model = OnnxVL.from_path(args.model)
    LocalHandler.model = model

    httpd = server.HTTPServer((args.host, args.port), LocalHandler)
    print(f"moondream local server on http://{args.host}:{args.port} (templates: {list(model.templates.keys())})")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        httpd.server_close()


if __name__ == "__main__":
    main()
