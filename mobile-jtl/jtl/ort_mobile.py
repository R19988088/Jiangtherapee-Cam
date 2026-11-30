"""Small float32 adapter for Android's existing ONNX Runtime shared library."""
import ctypes as c
import os
from pathlib import Path
import numpy as np

lib=c.CDLL(os.path.join(os.environ['JTL_LIB'],'libjtlort.so'))
ptr=c.c_void_p
floats=c.POINTER(c.c_float)
class Tensor(c.Structure):
    _fields_=[('name',c.c_char_p),('data',floats),('shape',c.c_int64*8),('rank',c.c_size_t),('count',c.c_size_t)]
for name,args,ret in [('open',[c.c_char_p],ptr),('close',[ptr],None),('error',[],c.c_char_p),('run',[ptr,c.POINTER(Tensor),c.c_size_t,c.POINTER(c.c_char_p),c.c_size_t],ptr),('output',[ptr,c.c_size_t,c.POINTER(Tensor)],c.c_int),('release',[ptr],None)]:
    fn=getattr(lib,'jtl_'+name);fn.argtypes=args;fn.restype=ret

def get_available_providers():return ['CPUExecutionProvider']
class SessionOptions:
    def add_session_config_entry(self,*args):pass
class RunOptions:
    terminate=False
class InferenceSession:
    def __init__(self,path,options=None,providers=None):
        self.key=Path(path).stem;self.handle=lib.jtl_open(os.fsencode(path))
        if not self.handle:raise RuntimeError(lib.jtl_error().decode())
    def __del__(self):
        if getattr(self,'handle',None):lib.jtl_close(self.handle)
    def run(self,names,inputs,options=None):
        if options and options.terminate:raise InterruptedError()
        names=names or ['graded_rgb' if self.key in ('portrait','landscape') else 'output']
        keys=[k.encode() for k in inputs];values=[np.ascontiguousarray(v,dtype='f') for v in inputs.values()]
        tensors=(Tensor*len(values))(*[Tensor(k,a.ctypes.data_as(floats),(c.c_int64*8)(*a.shape),a.ndim,a.size) for k,a in zip(keys,values)])
        outputs=(c.c_char_p*len(names))(*(n.encode() for n in names));res=lib.jtl_run(self.handle,tensors,len(values),outputs,len(names))
        if not res:raise RuntimeError(lib.jtl_error().decode())
        try:
            arrays=[]
            for i in range(len(names)):
                t=Tensor()
                if lib.jtl_output(res,i,c.byref(t)):raise RuntimeError(lib.jtl_error().decode())
                arrays.append(np.ctypeslib.as_array(t.data,shape=tuple(t.shape[:t.rank])).copy())
            return arrays
        finally:lib.jtl_release(res)
