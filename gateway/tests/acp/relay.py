"""Loopback HTTP relay with TLS and a test-only trust root."""
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import ssl
import json
import subprocess

def openssl(*args):
    subprocess.run(["openssl", *args], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

openssl("req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
        "-nodes", "-keyout", "ca.key", "-out", "ca.pem", "-subj", "/CN=LiNEBREAK fixture CA",
        "-addext", "basicConstraints=critical,CA:TRUE", "-days", "1")
openssl("req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
        "-keyout", "relay.key", "-out", "relay.csr", "-subj", "/CN=localhost")
Path("extensions").write_text("subjectAltName=IP:127.0.0.1\nbasicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\n")
openssl("x509", "-req", "-in", "relay.csr", "-CA", "ca.pem", "-CAkey", "ca.key",
        "-CAcreateserial", "-out", "relay.pem", "-extfile", "extensions", "-days", "1")

class Receiver(BaseHTTPRequestHandler):
    def do_POST(self):
        assert self.headers["Content-Type"] == "application/json"
        assert not self.headers.get("Authorization") and not self.headers.get("Cookie")
        assert self.path == "/v2/notify/test-token"
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        status = int(Path("status").read_text()) if Path("status").exists() else 200
        self.send_response(status)
        if status in (429, 503):
            self.send_header("Retry-After", "1")
        self.end_headers()
        print(json.dumps(body), flush=True)

    def log_message(self, *_):
        pass

server = HTTPServer(("127.0.0.1", 0), Receiver)
tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
tls.load_cert_chain("relay.pem", "relay.key")
server.socket = tls.wrap_socket(server.socket, server_side=True)
print(f"https://127.0.0.1:{server.server_port}", flush=True)
server.serve_forever()
