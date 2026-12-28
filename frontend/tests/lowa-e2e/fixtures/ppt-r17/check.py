# SPDX-License-Identifier: AGPL-3.0-or-later
"""Saved package assertions; native reviewed r17 expectations, no prompt exemption."""
import importlib.util,json,sys
from pathlib import Path
from collections import Counter
HERE=Path(__file__).resolve().parent
def load(name):
 s=importlib.util.spec_from_file_location(name,HERE/(name+'.py'));m=importlib.util.module_from_spec(s);s.loader.exec_module(m);return m
fmt=load('format-contract');ph=load('placeholder-contract')
def inventory(file):
 parts,masters,_=fmt.read(file);p=ph.read(file)
 assert not p['badIds'],p['badIds']
 profiles=[]
 for m in masters:
  counts=Counter(l['name']for l in m['layouts']);assert all(n==1 for n in counts.values()),counts
  profiles.append({role:{k:v for k,v in fmt.profile(fmt.shape(m['root'],role),m['root'],role).items()if k in ('direction','alignment','fontSize','bullets','positionSize')}for role in ('title','body')})
 order=[]
 for m in masters:
  for l in m['layouts']:
   shapes=[]
   for s in l['root'].find('./'+fmt.P+'cSld/'+fmt.P+'spTree'):
    n=s.find('.//'+fmt.P+'cNvPr');h=s.find('.//'+fmt.P+'ph')
    if n is not None:shapes.append({'name':n.get('name'),'ph':None if h is None else h.attrib})
   order.append({'name':l['name'],'shapes':shapes})
 return {'placeholders':p,'masterProfiles':profiles,'layoutOrder':order}
if __name__=='__main__':
 actual=json.loads(json.dumps(inventory(sys.argv[1])));expected=json.loads((HERE/'expected.json').read_text())[sys.argv[2]]
 assert actual==expected, 'r17 saved master/layout structure, direction, formatting, order or names differ: '+sys.argv[2]
 print('PASS',sys.argv[2])
