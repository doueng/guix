# In a Rex pane (which sets OSC7577_TOKEN), go through rex-ssh, which reports
# an interactive ssh HOST so that a Rex restart brings it back (T234).
function ssh --wraps ssh --description 'ssh, resumable in Rex panes'
    if set -q OSC7577_TOKEN; and command -q rex-ssh
        command rex-ssh $argv
    else
        command ssh $argv
    end
end
