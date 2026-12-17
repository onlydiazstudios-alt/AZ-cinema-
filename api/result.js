import { receive } from "@vercel/queue";
import { getToken, replyTopic, json, validId } from "../lib/shared.js";
export default async function handler(req,res){
 if(req.method!=="GET") return json(res,405,{error:"Method not allowed"});
 const token=getToken(req); if(!token) return json(res,401,{error:"Pairing token required"});
 const id=String(req.query?.requestId||""); if(!validId(id)) return json(res,400,{error:"Invalid request id"});
 const found=[];
 try { await receive(replyTopic(token,id),"phone-"+id,async(message)=>{found.push(message);},{limit:1,visibilityTimeoutSeconds:30}); }
 catch(e){ if(e?.name!=="QueueEmptyError"&&!String(e?.message||"").toLowerCase().includes("empty")){console.error("AZ result poll failed",e?.message||e);return json(res,503,{error:"Response temporarily unavailable"});} }
 return json(res,200,found[0]||{pending:true});
}