import { receive } from "@vercel/queue";
import { getToken, commandTopic, deviceHash, json } from "../lib/shared.js";
export default async function handler(req,res){
 if(req.method!=="GET") return json(res,405,{error:"Method not allowed"});
 const token=getToken(req); if(!token) return json(res,401,{error:"Pairing token required"});
 const found=[];
 try { await receive(commandTopic(token),"tv-"+deviceHash(token),async(message,metadata)=>{found.push({message,metadata:{messageId:metadata?.messageId||null,deliveryCount:metadata?.deliveryCount||1}});},{limit:1,visibilityTimeoutSeconds:60}); }
 catch(e){ if(e?.name!=="QueueEmptyError"&&!String(e?.message||"").toLowerCase().includes("empty")){console.error("AZ queue poll failed",e?.message||e);return json(res,503,{error:"Queue temporarily unavailable"});} }
 return json(res,200,found[0]||{empty:true});
}