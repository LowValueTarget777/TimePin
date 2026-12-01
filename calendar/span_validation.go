package calendar

// Validate checks the same civil date, instant and time zone rules used by event writes.
func (s Span) Validate() error {
	_, err := s.bounds()
	return err
}
