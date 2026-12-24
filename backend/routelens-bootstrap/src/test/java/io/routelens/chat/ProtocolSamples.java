package io.routelens.chat;

import static io.routelens.chat.Protocol.*;

final class ProtocolSamples {
    static String frame(String type,String fields) {
        return "event: "+type+"\ndata: "+("{'type':'"+type+"'"+fields+"}").replace('\'','"')+"\n\n";
    }

    static final String ITEM = ",'output_index':0,'item':{'id':'i','type':'message','role':'assistant'}";
    static final String PART = ",'output_index':0,'item_id':'i','content_index':0";
    static final String CREATED = frame("response.created",",'response':{'id':'r','model':'returned'}");
    static final String OPEN = frame("response.output_item.added",ITEM);
    static final String CONTENT = frame("response.content_part.added",PART+",'part':{'type':'output_text'}");
    static final String DONE = frame("response.output_text.done",PART+",'text':'abc12345'")
            +frame("response.content_part.done",PART+",'part':{'type':'output_text','text':'abc12345'}");
    static final String MESSAGE = frame("message_start",",'message':{'role':'assistant','model':'returned',"
            +"'usage':{'input_tokens':10,'cache_creation_input_tokens':2,'cache_read_input_tokens':3,'output_tokens':1}}");
    static final String BLOCK = frame("content_block_start",",'index':0,'content_block':{'type':'text','text':''}");
    static final String STOP = frame("message_stop","");
    static final String REASON = frame("message_delta",",'delta':{'stop_reason':'end_turn'},'usage':{'output_tokens':13}");
    static final String UPDATE = frame("message_delta",",'delta':{},'usage':{'output_tokens':5}");
    static final String COUNTS = ",'usage':{'input_tokens':10,'input_tokens_details':{'cached_tokens':4},"
            +"'output_tokens':13,'output_tokens_details':{'reasoning_tokens':0},'total_tokens':23}";

    static String start(Protocol p) { return p == RESPONSES ? CREATED+OPEN+CONTENT : MESSAGE+BLOCK; }
    static String text(Protocol p,String value) {
        return p == RESPONSES ? frame("response.output_text.delta",PART+",'delta':'"+value+"'")
                : frame("content_block_delta",",'index':0,'delta':{'type':'text_delta','text':'"+value+"'}");
    }
    static String close(Protocol p) {
        return p == RESPONSES ? DONE+frame("response.output_item.done",ITEM) : frame("content_block_stop",",'index':0");
    }
    static String response(String status,String counts) {
        return frame("response."+status,",'response':{'id':'r','status':'"+status+"'"+counts+"}");
    }
    static String end(Protocol p) {
        return p == RESPONSES ? response("completed",COUNTS) : UPDATE+UPDATE+REASON+STOP;
    }
}
