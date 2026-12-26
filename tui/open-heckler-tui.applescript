property sessionTagValue : "heckler-tui@local"
property localCommand : "exec \"$HOME/.local/bin/heckler-tui\" --live"

on run
	connect()
end run

on reopen
	connect()
end reopen

on connect()
	set tagValue to sessionTagValue
	
	tell application "iTerm"
		set matchWindow to missing value
		set matchTab to missing value
		set matchSession to missing value
		
		repeat with w in windows
			repeat with t in tabs of w
				repeat with s in sessions of t
					try
						tell s to set sessionTag to (get variable named "user.sshTarget")
						if sessionTag is tagValue then
							set matchWindow to w
							set matchTab to t
							set matchSession to s
							exit repeat
						end if
					end try
				end repeat
				if matchSession is not missing value then exit repeat
			end repeat
			if matchSession is not missing value then exit repeat
		end repeat
		
		if matchSession is missing value then
			activate
			set newWindow to (create window with profile "heckler")
			tell current session of newWindow
				set variable named "user.sshTarget" to tagValue
				write text localCommand
			end tell
		else
			set miniaturized of matchWindow to false
			select matchTab
			select matchSession
			select matchWindow
			activate
		end if
	end tell
end connect
