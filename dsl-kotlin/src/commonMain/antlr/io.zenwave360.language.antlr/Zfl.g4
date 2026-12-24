grammar Zfl;

@parser::members {
    override fun match(ttype: Int): org.antlr.v4.kotlinruntime.Token {
        // hack to not parse a javadoc on its own line as a suffix javadoc: the line breaks are in hidden tokens
        if(context is Suffix_javadocContext && !isSuffixJavadoc()) {
            return currentToken!!;
        }
        return super.match(ttype);
    }

    // same code in _parser_members.java.txt
    private fun isSuffixJavadoc(): Boolean {
        val index = currentToken!!.tokenIndex;
        if(index > 0 && tokenStream.get(index - 1).text?.contains("\n") == true) {
            return false;
        }
        // LINE_COMMENT takes its line break: look in every hidden token up to the previous visible one
        var i = index - 1;
        while(i >= 0 && tokenStream.get(i).channel != org.antlr.v4.kotlinruntime.Token.DEFAULT_CHANNEL) {
            if(tokenStream.get(i).text?.contains("\n") == true) {
                // with no declaration after it, it stays with the previous one: not a syntax error
                val next = tokenStream.LA(2);
                return next == Tokens.RBRACE || next == Tokens.LBRACE || next == Tokens.COMMA || next == Tokens.JAVADOC;
            }
            i--;
        }
        return true;
    }
} // end members

LPAREN: '(';
RPAREN: ')';
LBRACE: '{';
RBRACE: '}';
LBRACK: '[';
RBRACK: ']';
OR: '|';
COMMA: ',';
COLON: ':';
TRUE: 'true';
FALSE: 'false';
NULL: 'null';
EQUALS: '=';
ARRAY: '[]';
OPTIONAL: '?';
DOT: '.';
SLASH: '/';

// Keywords
IMPORT: 'import';
CONFIG: 'config';
// Flow Keywords
FLOW: 'flow';
RULES: 'rules';
SYSTEMS: 'systems';
ZDL: 'zdl';
SERVICE: 'service';
COMMANDS: 'commands';
EVENTS: 'events';
START: 'start';
WHEN: 'when';
DO: 'do';
CALL: 'call';
ASYNC: 'async';
ON: 'on';
EMITS: 'emits';
RESPONSE: 'response';
FOR: 'for';
END: 'end';
COMPLETED: 'completed';
SUSPENDED: 'suspended';
CANCELLED: 'cancelled';
AND: 'and';

// field validators
REQUIRED: 'required';
UNIQUE: 'unique';
MIN: 'min';
MAX: 'max';
MINLENGTH: 'minlength';
MAXLENGTH: 'maxlength';
EMAIL: 'email';
PATTERN: 'pattern';
OPTION_NAME: '@' [a-zA-Z_][a-zA-Z0-9_]*;

fragment DIGIT : [0-9] ;
ID: [a-zA-Z_][a-zA-Z0-9_]*;
POLICY_ID: [a-zA-Z_][a-zA-Z0-9_-]*;
INT: '-'? DIGIT+ ;
NUMBER: '-'? DIGIT+ ([.] DIGIT+)? ;

// Comments
//SUFFIX_JAVADOC: {getCharPositionInLine() > 10}? '/**' .*? '*/';
//SUFFIX_JAVADOC: '/***' .*? '*/';
JAVADOC: '/**' .*? '*/';
LINE_COMMENT : '//' .*? '\r'? '\n' -> channel(HIDDEN) ; // Match "//" stuff '\n'
COMMENT : '/*' .*? '*/' -> channel(HIDDEN) ; // Match "/*" stuff "*/"

DOUBLE_QUOTED_STRING :  '"' (ESC | ~["\\])* '"' ;
SINGLE_QUOTED_STRING :  '\'' (ESC | ~['\\])* '\'' ;
fragment ESC :   '\\' ['"\\/bfnrt] ;

// Whitespace
WS: [ \t\r\n]+ -> channel(HIDDEN);

/** "catch all" rule for any char not matche in a token rule of your
 *  grammar. Lexers in Intellij must return all tokens good and bad.
 *  There must be a token to cover all characters, which makes sense, for
 *  an IDE. The parser however should not see these bad tokens because
 *  it just confuses the issue. Hence, the hidden channel.
 */
ERRCHAR: . -> channel(HIDDEN);

// Rules
zfl: import_* config? systems? flow* EOF;

import_: '@import' LPAREN (import_value | import_key COLON import_value) RPAREN;
import_key: ID;
import_value: string;
global_javadoc: JAVADOC;
javadoc: JAVADOC;
suffix_javadoc: JAVADOC;

// values
keyword: ID | IMPORT | CONFIG | FLOW | RULES | SYSTEMS | ZDL | SERVICE | COMMANDS | EVENTS | START | WHEN | DO | FOR | END | COMPLETED | SUSPENDED | CANCELLED | AND | ASYNC | RESPONSE | REQUIRED | UNIQUE | MIN | MAX | MINLENGTH | MAXLENGTH | EMAIL | PATTERN;

//complex_value: value | array | object;
//value: simple | object;
//string: keyword | SINGLE_QUOTED_STRING | DOUBLE_QUOTED_STRING;
//simple: keyword | SINGLE_QUOTED_STRING | DOUBLE_QUOTED_STRING | INT | NUMBER | TRUE | FALSE | NULL;
//pair: keyword COLON value;
//object: LBRACE pair (COMMA pair)* RBRACE;
//array: LBRACK? value (COMMA value)* RBRACK?;

complex_value : value | array_plain | pairs;
value: object| array | simple;
string: keyword | SINGLE_QUOTED_STRING | DOUBLE_QUOTED_STRING;
simple: ID | qualified_name | SINGLE_QUOTED_STRING | DOUBLE_QUOTED_STRING | INT | NUMBER | TRUE | FALSE | NULL | keyword;
qualified_name: ID (DOT ID)+;
object: LBRACE pair (COMMA pair)* RBRACE
      | LBRACE RBRACE;
pair: string COLON value;
array: LBRACK value (COMMA value)* RBRACK
     | LBRACK RBRACK;
array_plain: simple (COMMA simple)*;
pairs: pair (COMMA pair)*;

fields: (field COMMA?)*;
field: javadoc? annotations field_name field_type suffix_javadoc?;
field_name: keyword;
field_type: ID | ID ARRAY;

config: global_javadoc? CONFIG config_body;
config_body: LBRACE config_option* RBRACE;
config_option: field_name complex_value;

// @options
annotations: option*;
option: option_name (LPAREN option_value RPAREN)?; // (LPAREN option_value RPAREN)? | '@' option_name (LPAREN option_value RPAREN)?;
option_name: OPTION_NAME;
option_value: complex_value;

// systems block
systems: javadoc? annotations SYSTEMS LBRACE system* RBRACE;
system: javadoc? annotations system_name LBRACE system_body RBRACE;
system_name: ID;
system_body: system_services;
system_services: system_service*;
system_service: javadoc? annotations SERVICE system_service_name (FOR? LPAREN system_service_aggregates RPAREN)? (LBRACE system_service_body RBRACE)?;
system_service_name: ID;
system_service_aggregates: ID (COMMA ID)*;
system_service_body: COMMANDS COLON system_service_command_list;
system_service_command_list: ID (COMMA ID)*;

// flows
flow: javadoc? annotations FLOW flow_name LBRACE flow_body RBRACE;
flow_name: ID;
flow_body: (flow_view | flow_start | flow_when | flow_timer | flow_do | flow_end | flow_rules)*;

// view: the aggregates of one flow instance and how each reaches the instance key
// `view`, `timer`, `by`, `after`, `at` and `unless` are contextual: IDs that the listener checks, so they stay usable as names
flow_view: javadoc? annotations flow_view_keyword flow_view_name flow_view_by flow_view_key LBRACE (flow_view_member COMMA?)* RBRACE;
flow_view_keyword: ID;
flow_view_name: ID;
flow_view_by: ID;
flow_view_key: flow_view_aggregate flow_view_path;
flow_view_member: flow_view_aggregate ARRAY? flow_view_path?;
flow_view_aggregate: ID;
flow_view_path: (DOT keyword)+;

// start events
flow_start: javadoc? annotations START flow_start_name LBRACE fields RBRACE;
flow_start_name: ID;

// when blocks
flow_when: javadoc? annotations WHEN flow_when_trigger DO flow_command_name (LBRACE flow_do_body RBRACE)?;
flow_when_trigger: flow_when_trigger_group (AND flow_when_trigger_group)*;
flow_when_trigger_group: flow_when_event_trigger ((COMMA | OR) flow_when_event_trigger)* (COMMA | OR)?;
flow_when_event_trigger: ID;
flow_command_name: ID;

// timers: armed by an event or at a view datum, disarmed by any `unless` event
flow_timer: javadoc? annotations flow_timer_start (flow_timer_after | flow_timer_at) flow_timer_unless? DO flow_command_name (LBRACE flow_do_body RBRACE)?;
flow_timer_start: ID;
flow_timer_after: flow_timer_keyword flow_timer_event flow_timer_duration;
flow_timer_keyword: ID;
flow_timer_event: ID;
flow_timer_duration: DOUBLE_QUOTED_STRING | SINGLE_QUOTED_STRING;
flow_timer_at: flow_timer_keyword flow_view_aggregate flow_view_path;
flow_timer_unless: flow_timer_keyword flow_timer_event (COMMA flow_timer_event)*;

// action blocks
flow_do: javadoc? annotations DO flow_command_name LBRACE flow_do_body RBRACE;
flow_do_body: flow_do_statement*;
flow_do_statement: flow_do_service | flow_do_call | flow_do_on | flow_do_signal | flow_do_noop;
flow_do_service: SERVICE flow_service_path;
// `returns` is contextual: an ID the listener checks, so it stays usable as a name
flow_do_call: ASYNC? CALL (flow_command_name | flow_qualified_command) flow_call_returns?;
// a command of a system's ZDL that the flow does not declare: `System.Service.command`
flow_qualified_command: flow_qualified_system DOT flow_qualified_service DOT flow_qualified_name;
flow_qualified_system: ID;
flow_qualified_service: ID;
flow_qualified_name: ID;
flow_call_returns: flow_call_returns_keyword flow_view_aggregate;
flow_call_returns_keyword: ID;
// `on` takes events, a state condition `{ Member: STATE }` or `rules(name)`
flow_do_on: annotations ON (flow_event_list | flow_condition | flow_on_rules) (CALL (flow_command_name | flow_qualified_command) | flow_signal_body | flow_noop);
flow_do_signal: annotations flow_signal_body;
flow_do_noop: annotations flow_noop;
// `noop` and `not` are contextual words, as `view` and `timer`
flow_noop: flow_noop_keyword (LPAREN flow_noop_reason RPAREN)?;
flow_noop_keyword: ID;
flow_noop_reason: DOUBLE_QUOTED_STRING | SINGLE_QUOTED_STRING;
flow_condition: LBRACE flow_condition_member (COMMA flow_condition_member)* COMMA? RBRACE;
// `not` and `any` are contextual words: IDs before the state, the listener checks which
flow_condition_member: flow_view_aggregate COLON flow_condition_word* flow_end_state_value;
flow_condition_word: ID;
flow_on_rules: RULES LPAREN flow_on_rules_name RPAREN;
flow_on_rules_name: ID | POLICY_ID | DOUBLE_QUOTED_STRING | SINGLE_QUOTED_STRING;
flow_signal_body: ((EMITS RESPONSE?) | RESPONSE) flow_event_list;
flow_event_list: flow_event_name (COMMA flow_event_name)*;
flow_service_path: flow_service_segment ((DOT | SLASH) flow_service_segment)*;
flow_service_segment: ID;
flow_event_name: ID;

// end block
flow_end: javadoc? annotations END LBRACE flow_end_outcomes RBRACE;
flow_end_outcomes: flow_end_outcome+;
flow_end_outcome: flow_end_outcome_name COLON flow_end_outcome_list flow_end_states?;
flow_end_outcome_name: keyword;
flow_end_outcome_list: flow_end_outcome_event (COMMA flow_end_outcome_event)*;
flow_end_outcome_event: ID;
// expected state of each view aggregate once the instance is at rest; `none`: it does not exist
flow_end_states: LBRACE (flow_end_state (COMMA flow_end_state)* COMMA?)? RBRACE;
flow_end_state: flow_view_aggregate COLON flow_end_state_value;
flow_end_state_value: keyword | LBRACK keyword (COMMA keyword)* RBRACK;

flow_rules: RULES (LPAREN rules_aggregate RPAREN)? LBRACE flow_rule* RBRACE;
rules_aggregate: ID;
flow_rule: javadoc? annotations flow_rule_name flow_rule_value;
flow_rule_name: ID | POLICY_ID;
flow_rule_value: simple;
