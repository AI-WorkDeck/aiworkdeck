#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Rehearsal mode only: stands in for the SMS service and the AI model, so that a first installation can be tried
without any provider account. Listens on loopback; the code sent to a phone is written to the log file."""
import json, os, re, urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
LOG = os.environ.get('REHEARSAL_LOG', '/var/lib/aiworkdeck/rehearsal/requests.log')
def log(*a):
    with open(LOG,'a') as f: f.write(' '.join(map(str,a))+'\n')
def model(i, inp, out):
    return {"model":i,"name":i,"capabilities":["TG"],"features":["function-calling"],
      "model_info":{"context_window":131072,"max_input_tokens":129024,"max_output_tokens":8192},
      "inference_metadata":{"request_modality":["Text"],"response_modality":["Text"]},
      "prices":[{"range_name":"Default","prices":[{"type":"input_token","price":inp,"price_unit":"每百万tokens"},{"type":"output_token","price":out,"price_unit":"每百万tokens"}]}]}
class H(BaseHTTPRequestHandler):
    protocol_version='HTTP/1.1'
    def log_message(self,*a): pass
    def body(self):
        if 'chunked' in self.headers.get('Transfer-Encoding','').lower():
            b=b''
            while True:
                n=int(self.rfile.readline().split(b';')[0],16)
                if n==0: self.rfile.readline(); return b
                b+=self.rfile.read(n); self.rfile.readline()
        return self.rfile.read(int(self.headers.get('Content-Length') or 0))
    def out(self,code,b=b'',ct='application/json',h=None):
        if isinstance(b,(dict,list)): b=json.dumps(b,ensure_ascii=False).encode()
        self.send_response(code); self.send_header('Content-Type',ct); self.send_header('Content-Length',str(len(b)))
        for k,v in (h or {}).items(): self.send_header(k,v)
        self.end_headers()
        if self.command!='HEAD': self.wfile.write(b)
    def handle_any(self):
        host=(self.headers.get('Host') or '').split(':')[0]; u=urllib.parse.urlsplit(self.path); data=self.body()
        if host=='dysmsapi.aliyuncs.com':
            q=dict(urllib.parse.parse_qsl(data.decode() or u.query)); log('SMS',q.get('PhoneNumbers'),q.get('SignName'),q.get('TemplateCode'),q.get('TemplateParam'))
            return self.out(200,{"Code":"OK","Message":"OK","RequestId":"x","BizId":"x"})
        if host=='dashscope.aliyuncs.com':
            log('AI',self.command,self.path,len(data))
            if u.path.endswith('/models'): return self.out(200,{"success":True,"output":{"total":2,"models":[model('qwen3.8-max',"12","36"),model('qwen3.8-flash',"0.8","2.7")]}})
            r=json.loads(data); txt='这是演练模式的模拟回答，没有调用真实模型。'+''.join('本轮用到的技能：%s。'%n for n in dict.fromkeys(re.findall(r'# Active Skill: ([^\\\n"]+)',json.dumps(r,ensure_ascii=False)))); usage={"prompt_tokens":100,"completion_tokens":12,"total_tokens":112}
            base={"id":"fake-1","model":r.get('model'),"created":1}
            if r.get('stream'):
                ev=[{**base,"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":c},"finish_reason":None}]} for c in txt]
                ev+=[{**base,"object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]},{**base,"object":"chat.completion.chunk","choices":[],"usage":usage}]
                return self.out(200,(''.join('data: %s\n\n'%json.dumps(e,ensure_ascii=False) for e in ev)+'data: [DONE]\n\n').encode(),'text/event-stream')
            return self.out(200,{**base,"object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":txt},"finish_reason":"stop"}],"usage":usage})
        log('OTHER',host,self.command,self.path); self.out(404,{"error":"not simulated"})
    do_GET=do_POST=do_PUT=do_DELETE=do_HEAD=handle_any
ThreadingHTTPServer(('127.0.0.1',18080),H).serve_forever()
